package cn.bijia.app.offline

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** Stub only the transport. No real model, network access or Android storage is required. */
class ModelStoreTest {
    @get:Rule val folder=TemporaryFolder()

    private class Reply(url:URL, private val status:Int, data:String="",
                        private val headers:Map<String,String> = emptyMap(),
                        private val stream:InputStream=data.byteInputStream()) : HttpsURLConnection(url) {
        override fun getResponseCode()=status
        override fun getHeaderField(name:String)=headers[name]
        override fun getInputStream()=stream
        override fun connect() {}
        override fun disconnect()=stream.close()
        override fun usingProxy()=false
        override fun getCipherSuite()="test"
        override fun getServerCertificates()=emptyArray<Certificate>()
        override fun getLocalCertificates():Array<Certificate>?=null
    }

    private fun file(name:String, content:String):ModelFile {
        val bytes=content.toByteArray()
        val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return ModelFile(name,"https://huggingface.co/test/resolve/fixture/$name",bytes.size.toLong(),hash)
    }
    private val pack=ModelPack("a","A",file("weights.gguf","abcde"),file("vision.gguf","xyz"))

    private suspend fun failed(store:ModelStore,target:ModelPack=pack):String {
        val error=runCatching { store.install(target) {} }.exceptionOrNull()
        assertTrue(error is IOException)
        return error?.message.orEmpty()
    }

    @Test fun bundledPackResumesVerifiesAndNeverFallsBackToNetwork() = runBlocking {
        val builtIn=pack.copy(id=modelPacks.first().id)
        var attempt=0
        val store=ModelStore(folder.root,open={ error("Bundled files must stay offline") },asset={ name ->
            if(name==builtIn.weights.name) {
                when(attempt++) {
                    0 -> "ab".byteInputStream()
                    1 -> throw IOException("Test read failure")
                    else -> "abcde".byteInputStream()
                }
            } else if(attempt==3) {
                attempt++
                "bad".byteInputStream()
            } else "xyz".byteInputStream()
        })
        assertTrue(store.bundled(builtIn))
        assertFalse(store.bundled(pack))
        assertFalse(ModelStore(folder.root).bundled(builtIn))
        assertTrue(failed(store,builtIn).contains("不完整"))
        assertTrue(failed(store,builtIn).contains("提取失败"))
        assertTrue(failed(store,builtIn).contains("SHA-256"))
        assertFalse(store.installed(builtIn))
        val progress=mutableListOf<Long>()
        store.install(builtIn) { progress.add(it) }
        assertEquals(5L,progress.first())
        assertEquals(builtIn.bytes,progress.last())
        assertEquals("abcde",store.fileFor(builtIn.weights).readText())
        assertEquals("xyz",store.fileFor(builtIn.vision).readText())
        assertTrue(store.installed(builtIn))
    }

    @Test fun resumesAcrossHuggingFaceRedirectsAndPublishesOnlyBothVerifiedFiles() = runBlocking {
        val replies=mutableListOf<Reply>()
        val store=ModelStore(folder.root,open={ url ->
            when(replies.size) {
                0 -> Reply(url,200,"ab")
                1 -> Reply(url,302,headers=mapOf("Location" to "https://cas-bridge.xethub.hf.co/blob"))
                2 -> Reply(url,307,headers=mapOf("Location" to "https://us.aws.cdn.hf.co/blob?signature=test"))
                3 -> Reply(url,206,"cde",mapOf("Content-Range" to "bytes 2-4/5","Content-Length" to "3"))
                4 -> Reply(url,200,"xyz")
                else -> error("Already installed")
            }.also { replies.add(it) }
        })
        assertTrue(failed(store).contains("不完整"))
        assertFalse(store.fileFor(pack.weights).exists())
        val progress=mutableListOf<Long>()
        store.install(pack) { progress.add(it) }
        assertEquals(2L,progress.first())
        assertEquals(8L,progress.last())
        assertEquals("abcde",store.fileFor(pack.weights).readText())
        assertEquals("xyz",store.fileFor(pack.vision).readText())
        assertTrue(store.installed(pack))
        for(reply in replies.slice(1..3)) {
            assertFalse(reply.instanceFollowRedirects)
            assertEquals("bytes=2-",reply.getRequestProperty("Range"))
            assertEquals("identity",reply.getRequestProperty("Accept-Encoding"))
        }
        store.install(pack) {}
        assertEquals(5,replies.size)
    }

    @Test fun invalidRangeCannotAppendAndIgnoredRangeRestartsCleanly() = runBlocking {
        var index=0
        val store=ModelStore(folder.root,open={ url ->
            when(index++) {
                0 -> Reply(url,200,"ab")
                1 -> Reply(url,206,"cde",mapOf("Content-Range" to "bytes 1-3/5"))
                2 -> Reply(url,200,"abcde")
                3 -> Reply(url,200,"bad")
                else -> Reply(url,200,"xyz")
            }
        })
        assertTrue(failed(store).contains("不完整"))
        assertTrue(failed(store).contains("续传范围"))
        assertTrue(failed(store).contains("SHA-256"))
        assertFalse(store.installed(pack))
        assertTrue(store.fileFor(pack.weights).isFile)
        assertFalse(store.fileFor(pack.vision).exists())
        val progress=mutableListOf<Long>()
        store.install(pack) { progress.add(it) }
        assertEquals(5L,progress.first())
        assertTrue(store.installed(pack))
        assertEquals("abcde",store.fileFor(pack.weights).readText())
    }

    @Test fun rejectsUntrustedRedirectsAndChecksSpaceBeforeOpeningConnections() = runBlocking {
        val full=ModelStore(folder.root,open={ error("No available storage") },available={ pack.bytes-1 })
        assertTrue(failed(full).contains("存储空间不足"))
        for(location in listOf("http://huggingface.co/x","https://huggingface.co.attacker.invalid/x",
            "https://user@cdn-lfs-us-1.hf.co/x","https://huggingface.co:8443/x","//untrusted.invalid/file")) {
            var calls=0
            val store=ModelStore(folder.root,open={ url ->
                calls++
                Reply(url,302,headers=mapOf("Location" to "$location?secret=test"))
            })
            val message=failed(store)
            assertTrue(message.contains("不受信任"))
            assertFalse(message.contains("secret"))
            assertEquals(1,calls)
        }
    }

    @Test fun sameNamesInOtherPacksAreNotOverwrittenOrDeleted() = runBlocking {
        val other=pack.copy(id="b",weights=file("weights.gguf","ABCDE"),vision=file("vision.gguf","XYZ"))
        val responses=listOf("abcde","xyz","ABCDE","XYZ").iterator()
        val store=ModelStore(folder.root,open={ Reply(it,200,responses.next()) })
        store.install(pack) {}
        store.install(other) {}
        assertEquals("xyz",store.fileFor(pack.vision).readText())
        store.remove(pack)
        assertFalse(store.installed(pack))
        assertTrue(store.installed(other))
        assertEquals("XYZ",store.fileFor(other.vision).readText())
    }

    @Test fun cancellationClosesBlockedStreamBeforeAllowingRemoval() = runBlocking {
        val entered=CountDownLatch(1)
        val closed=CountDownLatch(1)
        val stream=object:InputStream() {
            override fun read():Int {
                entered.countDown()
                if(!closed.await(5,TimeUnit.SECONDS)) error("Cancellation did not disconnect the socket")
                throw IOException("Closed")
            }
            override fun close() { closed.countDown() }
        }
        val store=ModelStore(folder.root,open={ Reply(it,200,stream=stream) })
        val task=launch(Dispatchers.IO) { store.install(pack) {} }
        assertTrue(entered.await(5,TimeUnit.SECONDS))
        assertThrows(IOException::class.java) { store.remove(pack) }
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
        assertFalse(store.installed(pack))
        store.remove(pack)
        assertTrue(folder.root.walkTopDown().none { it.isFile })
    }
}
