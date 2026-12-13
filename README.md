# Colab Tavern Android

使用自己的 Google 账号，在 Android 手机上管理 Colab 算力、运行 GLM-Steam 320B 并进行普通对话或角色扮演。界面使用 [Native Shell（NSH）](https://github.com/longbridge/nsh)，由 Kotlin 宿主处理授权、前台服务、加密存储和本地 API。

**只发布源代码。** 每位使用者自行生成签名，创建自己的 Google Cloud 项目和 Android OAuth 客户端，再编译安装。项目不附带任何可复用的账号授权。

**[从零配置 Google Cloud 与编译安装 →](docs/SETUP.md)**　·　[运行流程与兼容边界](docs/DESIGN.md)　·　[AGPL-3.0](LICENSE)

<p>
<img src="docs/screens/home.png" width="30%" alt="控制台" />
<img src="docs/screens/models.png" width="30%" alt="模型与云盘" />
<img src="docs/screens/settings.png" width="30%" alt="Google 授权和接口设置" />
</p>

## 当前版本

0.1.0-alpha。已在 Android 16 x86_64 模拟器验证离线界面、角色与对话分支，在 Windows 上完成个人签名构建与离线测试。仍需使用者在自己的项目验证 Google 登录、Drive 选择器、实际 G4 申请、完整权重传输和云端推理。没有使用真实账号执行付费验收。

| 页面 | 功能 |
| --- | --- |
| 控制台 | 查看 GPU、内存、磁盘、分片进度、日志，按需检查资格、申请 G4 和停止释放 |
| 对话 | 多会话、Markdown、流式回复、折叠推理、编辑、重试、分支、长期记忆 |
| 酒馆 | 角色卡、多人轮流发言、世界书、正则、预设、JSONL 记录、变量和受限交互卡 |
| 模型 | 七种规格的 CPU 云盘预存、缓存检查、选择现有分片。G4 推理仅开放 IQ4_XS |
| 设置 | 独立 Drive 授权、空闲时间、API、采样、脚本权限、暗色与纯黑主题，可选 root Doze 豁免 |

## 运行一次

1. 按照[教程](docs/SETUP.md)完成签名、授权配置和安装。在控制台连接自己的账号，再检查硬件资格。**登录、打开聊天和 API 调用都不会自动申请算力。**
2. 如需预存，进入模型页检查云盘容量并确认申请高内存 CPU。直接推理也可以使用 Hugging Face，无需先把权重存入云盘。
3. 确认可用额度，手动启动 G4。IQ4_XS 含五个 GGUF 分片，共约 165.54 GiB。权重在云端下载及校验，手机无需保存。获得 G4 资格不代表库存、内存或磁盘容量足够。
4. 等到模型就绪后开始对话。模型由云端 llama.cpp 运行，64K 上下文，单路并发。内置聊天和外部接口共用这一通道。
5. 结束时点 **停止并释放**。滑掉界面会保留前台任务。默认空闲 30 分钟后尝试释放，设置为 0 可关闭空闲计时。失联保护独立运行。若释放未确认，请在 [Colab 管理会话](https://colab.research.google.com/) 核对。

CPU 和 GPU 都可能消耗计算单元。余额以 Colab 官方页面为准。请阅读 [Colab 使用限制](https://research.google.com/colaboratory/faq.html)，遵守订阅、交互式使用及模型许可要求。仅面向个人交互，不用于对公众提供托管服务。

## 本机兼容接口

模型就绪后默认监听 `127.0.0.1:8081`。客户端 Base URL 填 `http://127.0.0.1:8081/v1`。可在设置关闭接口、修改端口或添加 Bearer 密钥。

| 方法与路径 | 行为 |
| --- | --- |
| `GET /health` | 本地网关状态 |
| `GET /v1/models` | 当前单模型标识 |
| `POST /v1/chat/completions` | 文本消息，支持 SSE |
| `POST /v1/completions` | 文本补全，支持 SSE |

接口只接收有 Content-Length 的 JSON，正文最多 4 MiB。以下示例在手机终端运行，需先手动启动模型。

```sh
curl http://127.0.0.1:8081/v1/models
curl -N http://127.0.0.1:8081/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"TheDrummer/GLM-Steam-320B-A18B-v2","messages":[{"role":"user","content":"你好"}],"stream":true}'
```

启用密钥后两次请求都要加 `Authorization: Bearer <你的密钥>`。默认无密钥时，手机上的其他应用也可能调用本机端口。开启局域网会监听 `0.0.0.0`，使用明文 HTTP。请在可信网络设置强密钥，避免端口映射到公网。

## 贡献与验证

在装好 Android SDK 和 JDK 21 的 Windows x64 电脑上执行。离线测试使用本地替身，不会创建 Colab 实例。首次获取构建依赖需要联网。

```powershell
.\scripts\setup.ps1 -ToolsOnly
.\.sdk\nsh\bin\nsh.exe check ui
.\.sdk\nsh\bin\nsh.exe test ui
python -m pip install requests ipykernel
python -m unittest discover -s tests -v
python tests/kernel_smoke.py
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
python scripts/audit.py --apk app/build/outputs/apk/debug/app-debug.apk
```

`kernel_smoke.py` 使用本机临时 IPython 内核，检查初始化、消息、心跳、重连和停止。测试会替换云端部署、释放和推理，不请求远端资源。

CI 只构建和检查临时调试包，不上传 APK。凭据扫描使用文件名和特征规则，不能证明所有可能的秘密都不存在。提交前也请人工审阅变更。依赖和上游模型见 [第三方说明](THIRD_PARTY_NOTICES.md)。
