# 用自己的 Google 账号配置和编译

这份教程面向每一位自用者。每个人创建自己的签名、Google Cloud 项目和 Android OAuth 客户端。完成一次配置后，手机上就能调用 Google 的账号选择和授权界面。

**不需要向作者索取任何配置。** 请勿把 OAuth JSON、Client Secret、浏览器 Cookie、刷新令牌、rclone 配置、签名库或密码发到仓库。仓库没有提供共享 APK。

## 1. 准备电脑和手机

- Windows x64、PowerShell 7.2 或更高、JDK 21、Git 以及 Android Studio 的 Android SDK。下文使用 `pwsh`，Windows 自带的 PowerShell 5.1 不支持这些脚本。
- 在 Android Studio 的 SDK Manager 安装 Android SDK Platform 37.0、Build-Tools 36.0.0 和 37.0.0、Platform-Tools。需要接受 Android SDK 许可。构建会下载 Gradle、Maven 依赖和 [Native Shell 0.9.0](https://github.com/longbridge/nsh/releases/tag/v0.9.0)。
- 手机使用 Android 9 或更高，正式构建面向 arm64-v8a。更新 Google Play 服务、系统 WebView 和浏览器，先在系统里登录准备配置的 Google 账号。无 Play 服务时仍可管理本地资料，Google 授权无法正常工作。
- 需要能使用 Colab 的账号。先在 [Colab](https://colab.research.google.com/) 核对可用计算单元、订阅、区域和运行时资格。Google Cloud OAuth 授权本身不提供 G4、计算单元或云盘容量。

在 PowerShell 7 里执行以下命令。若安装位置不同，请先改前两行。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
git clone https://github.com/yu1101610062/Colab-Tavern-Android.git
Set-Location Colab-Tavern-Android
.\scripts\setup.ps1
```

也可以下载仓库 ZIP 并解压，在含 `gradlew.bat` 的项目目录运行脚本。若可信的已下载脚本被 Windows 标记，先检查脚本内容，并在文件属性里解除该文件的锁定。

## 2. 记下自己的签名指纹

`setup.ps1` 检查 NSH 压缩包的 SHA-256，首次运行会在个人主目录创建签名库 `.colab-tavern\tavern.p12`，别名为 `tavern`。按提示输入至少 8 位密码，妥善备份签名库和密码。再次运行会读取原有签名。

在输出中找到 `SHA1` 这一行。需要复制的是由冒号分隔的 20 组十六进制数字。控制台应填写以下两项。

| 字段 | 填写内容 |
| --- | --- |
| Android 软件包名称 | `io.github.colabtavern.android` |
| SHA-1 证书指纹 | 自己的脚本输出的 SHA1，保留冒号 |

同一包名与签名组合只能绑定一个 Google Cloud 项目。每个人生成不同的签名即可使用相同的源代码和包名。[Google 关于重复 OAuth 客户端的说明](https://support.google.com/firebase/answer/6401008)

## 3. 在 Google Cloud 创建自己的应用

1. 在电脑浏览器确认右上角的 Google 账号与手机上要使用的账号一致。进入 [Google Cloud 项目选择器](https://console.cloud.google.com/projectselector2/home/dashboard)，创建独立项目，例如 `Tavern Personal`，选中它。
2. 推荐自用账号进入 [Google Auth Platform 个人模式向导](https://console.cloud.google.com/auth/overview/personal)。再次核对项目和账号。选择 **Personal / 个人**，按提示填写自己的应用名称和邮箱。个人模式仅允许创建者账号授权，选定后不能换成其他受众。请阅读 [Google 个人模式说明](https://support.google.com/cloud/answer/15544987?hl=en)。
3. 应用类型选择 **Android**，名称可填 `Tavern Phone`。填入上表的包名和 SHA-1，完成创建。若向导已经创建了 Android 客户端，直接在 [客户端列表](https://console.cloud.google.com/auth/clients) 中核对，无需重复创建。
4. 如果当前项目没有个人模式入口，可新建项目，或在 [Google Auth Platform](https://console.cloud.google.com/auth/overview) 配置 Branding、Audience、Data Access。个人 Gmail 可选 **External / 外部** 并保留 **Testing / 测试中**，在 Audience 的 Test users 中添加自己完整的 Google 邮箱，再到 Clients 创建 **Android** 客户端，填写上表内容。测试模式可能要求周期性重新授权。组织账号还需遵守管理员策略。
5. 如果界面要求配置 OAuth 数据访问范围，请按下表添加本项目使用的范围。若搜不到 Colab，先按下一节启用相应 API，刷新页面后再查找或手动添加完整范围。

| 范围 | 使用时机 |
| --- | --- |
| `openid`、`https://www.googleapis.com/auth/userinfo.email` | 连接时识别当前账号，避免用其他账号释放实例 |
| `https://www.googleapis.com/auth/colaboratory` | 列举硬件资格、创建、连接与释放自己的 Colab 实例 |
| `https://www.googleapis.com/auth/drive.file` | 预存、检查缓存、选取文件或启用云盘优先时单独请求 |

无需创建 Web 客户端、填写重定向 URI 或下载客户端配置。无需在代码中粘贴 Client ID。应用使用 Google Play 服务的 [AuthorizationClient](https://developer.android.com/identity/authorization) 按 Android 包名和签名完成授权。

## 4. 启用 API

在同一个项目的 [API 库](https://console.cloud.google.com/apis/library) 分别打开下列页面，核对顶部项目名称，点击 **Enable / 启用**。已显示 **Manage / 管理** 的项目已启用。

- [Colab API](https://console.cloud.google.com/apis/library/colaboratory.googleapis.com) 使用 `colaboratory.googleapis.com`。不要选成 Vertex AI 或 Colab Enterprise。
- [Google Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com) 用于检查缓存和上传。
- [Google Picker API](https://console.cloud.google.com/apis/library/picker.googleapis.com) 用于手机上主动选取已有分片。参见 [原生移动端文件选择说明](https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker)。

仅从 Hugging Face 拉取并推理时，后两项可以延后到使用云盘功能之前。

## 5. 编译、安装和验证

在同一个 PowerShell 窗口、同一个仓库根目录运行以下命令，输入先前的签名密码。

```powershell
.\scripts\build.ps1
```

构建会执行 JVM 单元测试、生成个人签名的 release 包并使用 `apksigner` 验签。核对最后显示的 SHA-1，去掉冒号和大小写差异后应与第 2 步相同。安装文件位于 `app\build\outputs\apk\release\app-release.apk`。复制到手机安装，或在自己已授权的测试设备上通过 Android Studio 安装同一文件。

1. 打开控制台，点击 **连接 Google 账号**。只选择创建个人项目的账号。系统应展示你自己的 OAuth 应用名称。首次登录不会创建实例。
2. 点击 **检查硬件资格**。此操作查询 [Colab 运行时规格](https://developers.google.com/colab/api/reference/rest/v1beta/runtimespecs/list)，没有 G4 资格时不能启动 G4。
3. 选用云盘时，先在模型页选择 IQ4_XS，检查可用缓存，或用 **选择已有分片** 一次选中全部匹配文件。设置中打开 **推理时优先从云盘加载** 后，滚动到底部保存。新项目无法继承其他应用的云盘授权，已有文件需要重新选择。
4. 有 G4 资格、可用额度并接受成本后，再在控制台点击 **启动 G4 推理** 并确认。允许通知有助于随时停止。就绪后可以开始对话或连接 `http://127.0.0.1:8081/v1`。
5. 用完点击 **停止并释放**，等到确认无活动实例。若长时间显示待核验，保持联网并重新授权，在 [Colab](https://colab.research.google.com/) 的“运行时 → 管理会话”中核对。确认资源结束前不要卸载应用或清除数据。

## 常见问题

| 现象 | 排查方式 |
| --- | --- |
| Google 授权失败 10、DEVELOPER_ERROR | 逐字检查包名、证书 SHA-1、项目、Android 客户端类型。Android Studio 的 debug 包使用另一张证书。 |
| `client_user_mismatch` | 个人模式只允许创建项目的账号。核对手机选中的 Google 账号。 |
| `access_denied` | 检查同意屏幕、测试用户、组织管理员策略和授权范围。不要把账号或密码交给别人。 |
| HTTP 403 或 `SERVICE_DISABLED` | 在同一个项目启用对应 API，等待配置生效。另查配额、账号权限和区域。 |
| 找不到同名分片 | 重新用文件选择器授权。大小和哈希必须匹配固定版本。预存只在目标目录去重。 |
| 没有独立的 Drive 文件权限 | 更新 Play 服务，在停止实例后撤销授权再重新连接。程序会拒绝向云端传递含其他权限的 Drive 授权。 |
| 无法覆盖安装 | 保持原签名库。不同签名无法原位升级。卸载会清除本地加密记录，先另行导出需要的对话与素材。 |
| NSH 下载失败 | 从 NSH 对应版本的官方 Release 获取 `nsh-windows-x86_64.zip` 和 `nsh-embed-android.zip`，原名放在项目 `.sdk` 下再运行。脚本仍会核对哈希。 |
| 在其他设备继续使用 | 同一账号可以自行在受信设备安装用同一密钥编译的包。新设备不会同步本地素材、授权或正在运行的会话。 |

升级时保留个人签名库，在项目目录执行 `git pull --ff-only` 后再运行 `.\scripts\build.ps1`。无需重新创建 OAuth 客户端。
