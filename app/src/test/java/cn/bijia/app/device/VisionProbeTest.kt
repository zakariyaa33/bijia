package cn.bijia.app.device

import android.graphics.BitmapFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisionProbeTest {
    @Test fun sendsRenderedDigitsOnlyInTheJpeg() = runBlocking {
        LocalHttpStub { request ->
            val response=when(request.path) {
                "/v1/models" -> """{"data":[{"id":"minicpm-v-4.7-1b"}]}"""
                "/v1/chat/completions" -> {
                    val parts=JSONObject(String(request.body)).getJSONArray("messages")
                        .getJSONObject(0).getJSONArray("content")
                    assertFalse(parts.getJSONObject(0).getString("text").contains("357"))
                    val image=parts.getJSONObject(1).getJSONObject("image_url").getString("url")
                    val raw=Base64.getDecoder().decode(image.substringAfter("base64,"))
                    val bitmap=BitmapFactory.decodeByteArray(raw,0,raw.size)
                    assertEquals(320,bitmap.width)
                    assertEquals(160,bitmap.height)
                    val pixels=IntArray(bitmap.width*bitmap.height)
                    bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
                    bitmap.recycle()
                    assertTrue(pixels.count { (it and 255)<100 } in 1000..20000)
                    """{"model":"minicpm-v-4.7-1b","choices":[{"finish_reason":"stop","message":{"content":"{\"n\":357}"}}]}"""
                }
                else -> error("Unexpected request")
            }
            LocalHttpStub.Reply(response.toByteArray())
        }.use { local ->
            val client=CpmClient(DeviceConfig(local.port,"local-model",18765,"screen",LocalModel.MINI))
            client.probe(357)
        }
    }
}
