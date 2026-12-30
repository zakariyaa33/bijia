package cn.bijia.app.display

import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SignatureException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException

/** Only a fixed status crosses Binder. Never surface provider errors, codes or addresses. */
internal enum class PairResult(val wire:Int,val message:String) {
    Paired(1,""),
    Failed(0,"未完成本机配对，请在无线调试中重新生成配对码。"),
    NoWindow(2,"未找到本机配对窗口。请重新生成配对码，保持弹窗打开，在拾价通知中回复，或让两个窗口同时可见。"),
    Identity(3,"无法生成或读取本机配对凭据。请解锁手机后重试。"),
    Unreachable(4,"发现了配对服务，但连接已中断。请保持 Wi-Fi 连接，重新打开配对窗口再试。"),
    Handshake(5,"已找到配对服务，但安全连接未完成（T1）。请保留此提示，无需反复输码。"),
    Exchange(6,"已连到配对服务，但未完成验证。请在系统弹窗保持打开时输入最新的 6 位配对码。"),
    DiscoveryBlocked(7,"无法在本机查找配对服务。请检查拾价的联网权限和无线调试开关。"),
    Signing(8,"手机未能使用配对密钥签名（T2）。请解锁后重试，仍失败请保留此提示。"),
    Provider(9,"无法初始化配对加密组件（T3）。请保留此提示，无需反复输码。"),
    Certificate(10,"未通过配对证书检查（T4）。请检查手机日期和时间。"),
    Negotiation(11,"本机配对服务未完成加密握手（T5）。请保留此提示，无需反复输码。"),
    Session(12,"配对加密组件无法读取安全会话（T6）。请保留此提示，无需反复输码。"),
    Protocol(13,"本机配对服务的安全协议出错（T7）。请保留此提示，无需反复输码。");

    companion object {
        fun fromWire(value:Int)=entries.firstOrNull { it.wire==value } ?: Failed
    }
}

// Only classify exception types. Provider messages can include device details.
internal fun exchangeFailure(error:Exception):PairResult {
    val causes=generateSequence<Throwable>(error) { it.cause }.take(10).toList()
    return when {
        causes.any { it is CertificateException } -> PairResult.Certificate
        causes.any { it is InvalidKeyException || it is SignatureException || it is KeyStoreException ||
            it.javaClass.name=="android.security.KeyStoreException" } -> PairResult.Signing
        causes.any { it is ReflectiveOperationException } && causes.any { it is SSLException } -> PairResult.Session
        causes.any { it is GeneralSecurityException || it is ProviderException } -> PairResult.Provider
        causes.any { it is SSLHandshakeException } -> PairResult.Negotiation
        causes.any { it is SSLProtocolException } -> PairResult.Protocol
        causes.any { it is SSLException } -> PairResult.Handshake
        causes.any { it is SocketException || it is SocketTimeoutException } -> PairResult.Unreachable
        else -> PairResult.Exchange
    }
}

internal fun <T> performPairing(
    code:String,
    lookup:()->InetSocketAddress?,
    identity:()->T,
    exchange:(InetSocketAddress,T,ByteArray)->Unit
):PairResult {
    if(!validPairCode(code)) return PairResult.Failed
    val endpoint=try { lookup() } catch(_:Exception) { return PairResult.DiscoveryBlocked }
        ?: return PairResult.NoWindow
    val keys=try { identity() } catch(_:Exception) { return PairResult.Identity }
    val data=code.toByteArray(Charsets.US_ASCII)
    return try {
        exchange(endpoint,keys,data)
        PairResult.Paired
    } catch(error:Exception) { exchangeFailure(error) }
    finally { data.fill(0) }
}
