# 个人比价代理

这个可选服务让手机只持有个人访问令牌。OpenAI API 密钥留在你控制的服务器上。服务面向单人使用，采用 Node.js 24 内置功能，无需安装依赖。请参考 [OpenAI 密钥安全建议](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety)。

## 运行

1. 在服务器的密钥管理器或进程环境中设置下表变量。请勿将密钥、令牌、私钥或证书放在仓库、安装包、命令历史或聊天记录里。
2. 进入 `relay` 目录，执行 `node --test`。测试仅使用回环接口、虚构令牌和模拟上游，不读取云端凭据或消耗 API 额度。
3. 执行 `node server.mjs`。默认监听 `127.0.0.1:8787`。服务不打印请求、密钥和截图，启动成功时无输出。
4. 在拾价的设置中选择「个人后端」，填写完整的 HTTPS 地址，例如 `https://compare.example.org/v1/responses`。将示例域名换为你自己的域名，「后端访问令牌」填 `RELAY_TOKEN`。等待 App 获取可选模型，再选择适合比价的模型。

| 环境变量 | 设置 |
| --- | --- |
| `OPENAI_API_KEY` | 必填，个人 OpenAI 项目密钥，仅在服务器配置 |
| `RELAY_TOKEN` | 必填，用密码管理器生成独立随机令牌，推荐 64 位随机十六进制字符串 |
| `RELAY_MODEL` | 缺省为 `gpt-5.4-mini`，只允许一个指定模型 |
| `RELAY_MODELS` | 可选，填写逗号分隔的模型 ID，例如 `gpt-5.4-mini,gpt-5.4`。设置后将覆盖 `RELAY_MODEL`，每项都可用于比价请求 |
| `RELAY_HOST`、`RELAY_PORT` | 缺省为 `127.0.0.1` 和 `8787`。无 TLS 时只允许本机回环地址 |
| `TLS_CERT`、`TLS_KEY` | 可选，必须同时给出有效 PEM 证书链、私钥文件的绝对路径 |

## HTTPS 接入

- 已有 HTTPS 反向代理时，在同一台机器上把 `POST /v1/responses` 和 `GET /v1/models` 原路径转给 `http://127.0.0.1:8787`。保留 `Authorization` 和 JSON 请求体，允许 12 MiB 请求，读取超时至少 90 秒。关闭对请求头、请求体和响应体的记录与磁盘缓存。
- 直接提供 HTTPS 时，配置证书链和私钥，并将 `RELAY_HOST` 设为手机能访问的服务器 IP。证书须受手机信任，域名须匹配。建议只在自己的私有网络开放服务。

## 范围和限制

模型列表通过 [OpenAI 模型接口](https://developers.openai.com/api/reference/resources/models/methods/list) 查询。代理只返回服务端允许且当前账号可见的模型 ID。列表为空时请核对模型名和项目权限。收到 403 时请检查服务端密钥是否有读取模型列表的权限。模型可见并不保证支持识图、结构化输出和网页检索。

上游固定为 `https://api.openai.com/v1/responses` 和 `https://api.openai.com/v1/models`。代理拒绝重定向、其他路径和未获允许的模型、存储请求及远程图片。仅允许单次文字、可选 JPEG、结构化输出和限定在单个商城域名组的网页搜索，不允许图片与联网工具同时使用。代理不会读取购物账号或代为点击。

每分钟最多 36 次请求，最多 4 个并发，每次最多 5 次搜索工具调用、5700 个输出令牌和 8 MiB 图片。上游等待上限 85 秒，限流计数仅保存在当前进程。令牌持有人仍可消耗 API 额度，建议配置项目预算提醒并定期更换令牌。重启进程后新值生效。

对话、购物页面文字和截图会经过你的代理并转发给 OpenAI。服务要求 `store=false`。上游的数据保留规则请查阅 [OpenAI 数据控制说明](https://developers.openai.com/api/docs/guides/your-data)。本地测试无法验证真机访问、证书有效性、上游额度或商城页面覆盖率。
