# TLS 1.3 客户端证书自检

在项目根目录用 PowerShell 运行，依赖 Windows JDK 17 和缓存中的 `conscrypt-openjdk-uber:2.5.2`。也可用 `-JdkHome` 和 `-ConscryptJar` 指定本地路径。

```powershell
pwsh -NoProfile -File .\tools\tests\tls-client\run.ps1
```

三行 `PASS` 表示 Conscrypt、SunJSSE 都完成了双向认证，分别调用预期的 JCA 服务，且服务端拒绝了缺少客户端证书的连接。失败时命令返回非零退出码。

测试仅使用 `127.0.0.1` 和临时证书，密钥库读入后即删除。客户端用测试句柄模拟私钥不可导出。结果只覆盖桌面 JVM，Android Keystore、无线配对和副屏操作仍需单独验证。
