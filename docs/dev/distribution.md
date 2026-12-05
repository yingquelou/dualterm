# 分发渠道评估

截至 2026-12。回答两个问题：**能不能进 F-Droid 主库**，以及**除 GitHub Releases 之外还有哪些渠道值得投**。

结论按投入产出排序：

| 渠道 | 结论 | 主要卡点 | 备注 |
|---|---|---|---|
| GitHub Releases（现状） | 主渠道 | 无 | 全量包、签名自持、可回滚 |
| IzzyOnDroid | **建议立刻做** | 缺 fastlane 元数据 | 直接分发开发者签名 APK，几天内可上 |
| F-Droid 主库 | **条件可行** | jniLibs 里 4 个预编译 `.so` | 两条路，见下 |
| Google Play | 不做 | 下载执行代码 + 全盘存储权限申报 | targetSdk 已达标，卡在政策 |
| Accrescent | 排除 | 明令禁止 root 功能 | 且开发者白名单未开放 |
| 国内商店（小米/OPPO/vivo/应用宝/华为） | 不做 | 个人主体 + APP 备案 | 上一轮结论不变 |
| 酷安 | 可选曝光 | 实名 + 国内合规约束 | 当社区推广用，不当分发用 |
| APKPure / Uptodown / APKMirror | 被动 | 版本与签名不可控 | 不主动投，不反对被收录 |
| 三星 Galaxy Store / 亚马逊 | 不做 | 受众与地域不匹配 | 个人卖家也受限 |
| Obtainium / F-Droid 国内镜像 | 无需上架 | 无 | 加一行 README 说明即可受益 |

## 一、F-Droid 主库

### 逐条对照收录政策

| 要求 | 本项目 | 判定 |
|---|---|---|
| 许可证为 FLOSS | MIT | 通过 |
| 无 GMS / 闭源分析 / 广告 SDK | 零第三方依赖 | 通过 |
| 可命令行构建 | `gradlew` + NDK，无专有 IDE | 通过 |
| 二进制依赖须由源码构建 | `jniLibs` 的 proot / loader / talloc / shmem 来自 Termux `.deb` | **不通过** |
| 不得未经显式同意下载可执行文件 | 容器镜像是用户主动 `docker pull` 触发 | 通过（需在应用内与描述里写明） |
| 独立包名、仓库可公开访问 | `dev.dualterm`，GitHub 公开 | 通过 |
| Fastlane 元数据 | 缺 | 待补 |
| 版本 tag 与 versionCode 对应 | `v3.12.0` / `31200` | 通过 |

NDK 版本钉死不是障碍：F-Droid buildserver 会按 `ndkVersion` 现场装包，构建日志里已有 `28.2.13676358` 的安装记录。`compileSdk 36` 也在其构建工具覆盖范围内，属于"跑一次才知道"的小风险，不是政策门槛。

### 唯一的硬门槛：预编译的 proot

F-Droid 只允许少数几种预编译二进制（Debian main、可信 Maven 仓库、Android SDK/NDK、PyPI wheels 等），Termux 的 `.deb` 不在其列。也就是说，**只要 APK 里带着不是自己编译的 `libproot.so`，主库就不会收**。

想改也不能靠"运行时下载"绕过：`targetSdk 36` 下应用私有目录是 `noexec`，`nativeLibraryDir` 只读，运行期拿到的 proot 没有可执行位——这正是当初把 proot 塞进 `jniLibs` 的原因（见 `internals/container.md`）。所以只剩两条路。

**方案 A：出一个无容器的 F-Droid flavor（推荐先走这条）**

- 构建变体只保留本地 Shell + Docker/PRoot 之外的界面，`jniLibs` 为空；缺 proot 时现有代码已经会给出清晰提示。
- 成本：一个 flavor + 菜单里容器入口按构建开关隐藏 + 一段说明；代码改动很小。
- 代价：F-Droid 用户拿到的是"半个产品"，与 GitHub 包的功能集不一致，文档要分别写。
- 收益：能最快进入主库，顺带吃到国内镜像（TUNA / USTC / BFSU / NJU / SJTU / ISCAS 等），国内用户下载不再靠梯子。

**方案 B：构建期从源码编译 proot**

- vendored 源码（proot GPL-2.0、talloc LGPL、libandroid-shmem MIT）或 submodule，在 F-Droid 的 `prebuild` 里交叉编译出四个 `.so`。
- 成本高：talloc 走 Samba 的 waf、proot 需要 Termux 补丁、还要保证 16KB 页对齐与可复现；按周计，且要长期跟着上游补丁走。
- 收益：单一产品线，所有渠道同一份 APK、同一套功能。

### 进库之后的两件事

- **签名**：F-Droid 用自己的密钥重签，与 GitHub 包签名不同，两个来源不能互相覆盖升级。若要做可复现构建并在 `AllowedAPKSigningKeys` 里登记上游密钥，用户才能保留原签名无缝升级——这是进阶项，不是上架前提。
- **流程**：向 `fdroiddata` 提 MR（或先提 RFP issue），志愿者评审，每个版本补一个 build 块。周期取决于评审人力，**数周到数月**，且没有 SLA。

## 二、IzzyOnDroid

定位是第三方 F-Droid 兼容仓库，直接收录开发者自己签名、发布在 GitHub tagged release 上的 APK，每天抓一次更新。对本项目几乎是量身定做：

- 符合项：MIT、无追踪器、GitHub Release 有 APK 资产、单包 0.55MB（上限 30MB）、包名唯一、有长期维护意图。
- 预编译 proot 不构成拒绝理由：其政策对非自由组件按 Anti-Feature 披露而非一律拒绝，而 proot / talloc 本身就是自由软件——申请时主动说明即可，不要等对方来问。
- 更新链路零成本：`release.yml` 现有的 `dualterm-<版本>.apk` + `SHA256SUMS` 命名正好被它识别。
- 与 GitHub 包同签名，用户可以在两个来源之间无缝升级，这是它比 F-Droid 主库更省事的地方。

要准备的东西只有 fastlane 元数据（见第四节）和一句"容器模式会在用户主动操作下下载镜像"的说明。

## 三、其它渠道

**Google Play：不做。** 技术门槛其实都过了（targetSdk 36 满足 2026-08-31 起的 API 36 要求、NDK r28 已按 16KB 页对齐），卡的是三条政策：

1. **禁止下载执行代码**——容器镜像里是可执行的 ELF，PRoot 原生跑而不是在虚拟机/解释器里跑，套不上"WebView JS"那条豁免。这是容器模式的死结。
2. **`MANAGE_EXTERNAL_STORAGE` 要单独申报**，且只批文件管理、备份、杀毒等有限用途；"把 `/sdcard` 子目录绑进容器"不在清单里，大概率被驳。
3. **前台服务 `specialUse` 也要申报**，终端保活的理由需要说服审核。
4. 附带成本：个人账号需 12 名测试者连续 14 天、$25 注册费、身份验证。

除非另出一个"Play 版"（砍容器、改用 SAF 选目录），否则没有可操作空间；而 Play 在中国大陆不可用，投入产出更低。

**Accrescent：排除。** 其发布要求明确写"应用不得利用 root 权限实现任何功能"，本项目有 `su` 提权和 Docker 后端；另外开发者白名单目前不接受新申请。

**国内商店：维持上一轮结论。** 小米/OPPO/vivo/应用宝只收企业主体；华为个人可注册，但国内分发受 APP 备案约束，容器类功能是否被接受没有先例。

**酷安：当曝光渠道，不当分发渠道。** 玩机人群与本项目高度重合，个人实名即可提交，审核数个工作日。但它是国内应用商店，同样受备案/软著约束，且对 Root、容器类功能会问询——更稳的用法是用开发者号发图文，把下载指回 Releases。

**APKPure / Uptodown / APKMirror：不主动投。** 它们会二次包装下载器、版本与签名不受控，国内访问也不稳定；被自动收录不必反对，但不作为官方渠道宣传。

**三星 / 亚马逊：不做。** 受众与地域都不匹配，个人卖家还有额外限制。

**Obtainium / F-Droid 国内镜像：不需要上架。** Obtainium 用户把仓库 URL 加进去就能跟随 Releases 自动更新，README 里加一行"支持 Obtainium"即可；F-Droid 镜像则是在进入主库后自动受益。

## 四、与渠道无关、但分发前该补的三件事

1. **第三方许可声明**。APK 内含 proot（GPL-2.0）、talloc（LGPL）、libandroid-shmem（MIT），而 README 只写了 MIT。按 GPL 的分发要求，需要随包提供许可证文本与源码获取地址；F-Droid 评审会看这项，其它渠道则是法律风险。补一份 `THIRD_PARTY_NOTICES.md` 并从 README 链过去即可。
2. **Fastlane 元数据**。IzzyOnDroid 与 F-Droid 都读 `fastlane/metadata/android/<locale>/`：`short_description.txt`（≤80 字）、`full_description.txt`、`images/icon.png`（512×512）、`images/phoneScreenshots/`、`changelogs/<versionCode>.txt`（≤500 字）。建议 `en-US` 与 `zh-CN` 两套，截图可直接用 `site/assets` 里那两张实机图。
3. **测试密钥的定位**。`keystore/dualterm-test.jks` 是公开密钥（密码即 `dualterm`），正式包走 GitHub Secrets（v3.11.0 的证书指纹 `98fe8d25…` 与测试密钥 `43a6a809…` 不同）。建议在 `building.md` 明确一句"此密钥仅限本地测试，任何对外分发的包都不得使用"，避免 fork 照着用。

## 五、建议路线

1. 补 fastlane 元数据 + `THIRD_PARTY_NOTICES.md` + README 分发说明；
2. 提 IzzyOnDroid（一个 issue/MR，附上"预编译 proot 的来源与许可"说明）；
3. 看 Izzy 的反馈再决定 F-Droid 方向：先做方案 A（无容器 flavor）探路，方案 B 视是否有真实的 F-Droid 用户诉求再启动；
4. Play、Accrescent、国内商店不做；酷安只做曝光。
