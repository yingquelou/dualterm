# 构建与发布

## 环境

JDK 17、Android SDK（compileSdk / targetSdk 36）、Build Tools 36.0.0、NDK 28.2.13676358、CMake 3.22.1、AGP 8.13.2、Gradle 8.14.8。AGP 与应用配置见 `app/build.gradle`。

> **版本链为什么钉死**：AGP 8.x 硬性要求 JDK 17（AGP 7.x 才用 11），Gradle 8.14.8 是修掉 8.7 那一批已公开安全公告的 8.14 末版；AGP 8.2 只支持到 API 34，要 `compileSdk 36` 必须升 8.13。**用哪个 JDK 编由 Gradle 管**：`app/build.gradle` 的 `java.toolchain` 声明 17，候选路径在 `gradle.properties` 的 `org.gradle.java.installations.paths`（指向仓库内 `.toolchain/jdk/jdk-17.0.2`；CI 上没有这个目录，忽略后由 `setup-java` 的 `JAVA_HOME` 提供 17）。**不要用环境里的 `JAVA_HOME` 决定编译器**——本机全局是 JDK 25，曾因此让本地包的 dex 比 CI 多 1,068 字节，见 [decisions 第 42 节](decisions/2026-12.md)。
>
> 钉 toolchain 之后本机与 CI 逐桶一致：dex 同为 126,633（未压缩 252,968），整包 612,801 vs
> 612,785，只差 lib 两桶各 8 字节的压缩抖动。`apk-budget.tsv` 按本机记账，CI 落在预算内。

**16KB 页对齐**：Android 15+ 有 16KB 内存页设备，ELF 的 `PT_LOAD` 必须按 0x4000 对齐，否则 so 加载失败。NDK r28 默认已按 16KB 链接，`app/src/main/cpp/CMakeLists.txt` 又显式加了 `-Wl,-z,max-page-size=16384` 双保险。`./gradlew checkReleaseApk` 会跑这一项（正式包四项校验之一）；注意 `useLegacyPackaging true` 下决定因素是 ELF 内的 `p_align`，不是 zipalign 的条目偏移。

## 构建

```bash
# 1. 打开工程
#    Android Studio → Open → dualterm/（首次 Sync 会提示安装 NDK 与 CMake，同意即可）

# 2. 准备容器运行时（只影响容器模式；不跑也能编译，本地模式照常可用）
./gradlew prepareRuntimeLibs        # 两个真机 ABI：arm64-v8a / armeabi-v7a
./gradlew prepareRuntimeArmv7       # 也可以只准备一个：prepareRuntimeArm64 / Armv7
#    → proot / loader / 依赖库 落进 app/src/main/jniLibs/<abi>/
#    → rootfs pack 默认不下载、不进包：镜像由应用内 docker pull / 导入 tar 获得
#      需要离线调试包时：WITH_ROOTFS=1 bash scripts/fetch-runtime.sh <abi>
#    → 产物在、脚本没改时任务是 UP-TO-DATE，不会每次重下

# 3. 出包（入口仍是 tools/build.sh：Gradle 决定不了的那几件环境变量由它兜）
bash tools/build.sh debug          # → app/build/outputs/apk/debug/app-debug.apk
bash tools/build.sh release        # → app/build/outputs/apk/release/app-release.apk
bash tools/build.sh clean          # 只清 app/build，不动 .toolchain 里的缓存
```

`assembleRelease` 自己会带上运行时准备（任务挂在 `mergeReleaseJniLibFolders` 之前），所以
第 2 步对正式包是可选的；debug 变体不挂——它还要 x86_64（模拟器专用），而 debug 是迭代
产物，缺运行时只是降级（[limitations](../limitations.md) 第 6 条）。

## 谁在管构建生命周期

构建、打包、校验都由 Gradle 任务驱动，清单在 `gradle/lifecycle.gradle`（取舍见
[decisions 第 43 节](decisions/2026-12.md)）。脚本只保留 Gradle 确实没有机制的部分：

| 要做的事 | 命令 | 谁在做 |
|---|---|---|
| 容器运行时进 `jniLibs` | `./gradlew prepareRuntimeLibs` | `Exec` 调 `scripts/fetch-runtime.sh`；重做与否由 inputs/outputs 判 |
| 出正式包 | `bash tools/build.sh release` | Gradle 出包；环境引导见下节 |
| 正式包四项校验（体积账 / 16KB 对齐 / 包内 ABI 清单 / JNI 符号齐全） | `./gradlew checkReleaseApk` | AGP artifact API 给 APK 路径 + `ZipFile` 查清单 + 两个 python 脚本 + NDK `llvm-nm` 对 `.dynsym` |
| JNI 头（`NativePty` 的签名） | 无需单独跑，编译 Java 时生成 | `JavaCompile.options.headerOutputDirectory`（javac `-h`），产物在 `app/build/generated/jni/`；`buildCMake*` 依赖它 |
| 本地门禁（零依赖 / 文档 / i18n / 九套回归） | `./gradlew verify` | 四个任务的合集，脚本仍是唯一实现 |
| CI | `.github/workflows/ci.yml` 的 `./gradlew verify` | 同一条命令，不再各写一份 |

**为什么还需要 `tools/build.sh`**：`GRADLE_USER_HOME` 必须在 wrapper 启动**之前**定下来（它决定
wrapper 去哪找分发包），那时还没有构建脚本可执行，Gradle 无法参与。漏掉它，wrapper 会去
`services.gradle.org` 下 130MB 的 Gradle 8.14.8，AGP 8.13.2 等插件也会重新联网解析；网络受限时
**不报错、十几分钟没有一个字**——2026-12-06 实测过：15 分钟只下到 14MB 的 `.part`，编译一步
都没走。所以入口脚本只做四件 Gradle 管不了的事：定位 JDK 17 / 暖缓存 / SDK；核对分发包与
AGP 真在缓存里（不在就当场停下，不让你白等）；默认 `--offline`；每 30 秒打一行心跳。它同时把
`-Dorg.gradle.java.home` 传给 Gradle，让守护进程也落在 17（环境里的 `JAVA_HOME` 是 25，见
[decisions 第 42 节](decisions/2026-12.md)）。

`gradlew` 本身也加了同一道预检：`GRADLE_USER_HOME` 里没有本次要用的分发包时直接退出并打印
两条出路（`tools/build.sh` 或 `DT_BUILD_ONLINE=1`）。CI 用 `CI` 变量跳过这道闸，显式联网用
`DT_BUILD_ONLINE=1` 跳过。

> 换机器或清过缓存后第一次构建仍需要联网把分发与依赖拉全：`DT_BUILD_ONLINE=1 bash tools/build.sh debug`。
> `.toolchain/` 不进版本库。`ANDROID_HOME` 取 `local.properties` 的 `sdk.dir` 或 `ANDROID_HOME` 环境变量。
> 换 JDK 出包用 `DT_JAVA_HOME=/path/to/jdk bash tools/build.sh release`，同时要改
> `gradle.properties` 里 toolchain 的候选路径，否则 javac 与守护进程会分家。

## 测试

桌面回归九套、真机冒烟与人工手测的分工、跑法与结果归档，统一在 [testing.md](testing.md)。
发布流水线在打包前会跑九套桌面回归（`./gradlew verify` 的一部分），任一失败即中止。

## 发布

`.github/workflows/release.yml` 负责发版。推送 `v*` tag 即出包并创建 Release：

```bash
git tag v3.6.0
git push origin v3.6.0
```

也可在 Actions 页面手动 `Run workflow` 并填入 tag；勾选 `dry_run` 时只构建并上传 artifact，不创建 Release，用于验证构建链。

流水线四件事：

1. `./gradlew verify`：零依赖、文档链接、i18n 基线与九套桌面回归（`checkZeroDeps` /
   `checkDocs` / `checkI18n` / `desktopTest` 的合集）
2. `./gradlew assembleRelease`：出包。**运行时不用单独准备**——`assembleRelease` 依赖
   `prepareRuntimeLibs`，由它按两个真机 ABI 调 `scripts/fetch-runtime.sh`（二进制不入库，
   见 `.gitignore`；不准备就会产出「能安装、但容器模式一进就报缺运行时」的包）。正式包不含
   `x86_64`，那份只在 debug 旁路包里，故任务也只拉两个 ABI。包的版本钉在脚本顶部
   （`PROOT_VERSION` / `LIBTALLOC_VERSION` / `LIBSHMEM_VERSION`），Termux 索引里的文件对不上
   就停下报错。升级运行时是显式动作：改版本号 → 重跑 `./gradlew prepareRuntimeLibs` →
   按新体积重记 `tools/apk-budget.tsv`，见 [decisions 第 37 节](decisions/2026-12.md)
3. 产物重命名为 `dualterm-<版本>.apk`，并附 `SHA256SUMS` 与 `BUILDINFO.txt`（由
   `tools/make-buildinfo.sh` 生成：commit / tag / worktree 是否干净 / JDK / Gradle / platform /
   build-tools / NDK / APK 摘要 / 两个 ABI 的 proot 指纹）。审核方与半年后的自己都要用它确认
   「这份 APK 的出处」；worktree 为 dirty 时说明同一 commit 也无法复现
4. `./gradlew checkReleaseApk`：四项校验——体积账（`check_apk_budget.py`）、64 位 so 的
   `PT_LOAD` 16KB 页对齐（`check_16k_align.py`）、包内 ABI 清单（两个真机 ABI 的 `libproot.so`
   必须在、`lib/x86_64/` 必须不在）、JNI 符号齐全（javac 生成头里的声明对包内
   `libptyterm.so` 的 `.dynsym`，用 NDK 的 `llvm-nm`）。APK 路径来自 AGP 的 artifact API，
   不写死输出目录

Release 说明由流水线按 tag 区间生成（`上一个 tag..本次 tag` 的提交列表），不使用 `--generate-notes`：后者在没有上一个 Release 时只输出一行 Full Changelog，首个发布会等于没有变更说明。同一 tag 重跑时会补传产物并刷新说明，不会产生第二个 Release。

**版本号**：tag `v3.6.0` → `versionName 3.6.0`、`versionCode 30600`（major×10000 + minor×100 + patch，单调递增，可覆盖升级）。

**签名**：仓库内的 `keystore/dualterm-test.jks` 是**测试签名**——等同 debug key，口令即 `dualterm`，公开可查，**不构成任何身份保证**。它只在没有配置 Secrets 的构建里兜底（本地随手出包、fork 后跑 CI）；正式发布使用维护者私钥。**任何对外分发的包都不得使用它**——包括交给第三方仓库的构建产物。

正式签名通过四个 Secrets 注入，2026-11-17 起生效：

| Secret | 对应 build.gradle | 内容 |
|---|---|---|
| `KEYSTORE_BASE64` | `DT_KEYSTORE` | 密钥库文件的 base64，**单行无换行**（`base64 -w0 x.jks`） |
| `KEYSTORE_PASSWORD` | `DT_STORE_PASSWORD` | 密钥库口令（storepass） |
| `KEY_ALIAS` | `DT_KEY_ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | `DT_KEY_PASSWORD` | 该条目口令（keypass） |

当前发布密钥的公开标识（可安全记录，用于核对「包是不是本工程签的」）：

- 别名 `dualterm`
- 证书 DN `CN=DualTerm, OU=dev, O=DualTerm, L=City, ST=Province, C=CN`
- RSA 4096 / SHA256withRSA；按 `-validity 10950` 生成，有效期到 2056 年前后（以 `keytool -list -v` 的 `Valid from` 为准）
- SHA-256 指纹 `98:FE:8D:25:CB:0F:CE:40:85:9E:0C:32:1A:26:DE:38:A9:29:B4:3C:AC:9C:BE:90:A2:8B:F7:85:71:10:18:AC`

核对任意发布包（不需要私钥）：

```bash
apksigner verify --print-certs dualterm-<版本>.apk | grep "SHA-256"
```

指纹不符即不是本工程正式签名的包。

**私钥保管**：

- 密钥库文件与口令**分开存放**——文件至少两份、异地离线（移动硬盘 / 加密 U 盘），口令进密码管理器；
- 密钥库**不入库**，放仓库目录之外（`.gitignore` 只忽略构建产物，`keystore/*.jks` 并未排除，测试签名是故意入库的）；
- GitHub Secrets **只写不读**，网页与控制台都看不到值，不能充当备份；
- 备份后要验：`keytool -list -keystore <副本> -storepass <口令>` 能看到 `PrivateKeyEntry` 才算有效副本。

**换签名的代价**：同一 `applicationId` 的升级包必须同签名。私钥丢失只能换包名重发，旧版本永远收不到更新；已装的旧签名包也无法覆盖升级（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`），需先卸载，容器与设置一并清空。因此不要在同一个版本号上悄悄换签名——应升版本号并在说明里写明（2026-11-17 的 3.6.0 是就地覆盖的例外：当时只有维护者自用）。

本地出签名包走同一条路：`bash tools/build.sh release`（未设置环境变量时使用测试签名），环境变量 `DT_KEYSTORE` / `DT_STORE_PASSWORD` / `DT_KEY_ALIAS` / `DT_KEY_PASSWORD` 可覆盖。

**Release 开 R8 + 资源收缩**（2026-11-28 起）：`minifyEnabled true` + `shrinkResources true`。
`dependencies` 块是空的（零第三方依赖），Release **431,489 字节**（2026-12-06 实测；
记账起点为 568,348，2026-11-28 时为 545,612）：dex 131KB、两个真机 ABI 各一份 proot
共 260KB、res 与 arsc 各十几 KB。2026-12-06 起正式包不再装 `x86_64`（省 146KB，
`abiFilters` 管不住 `jniLibs` 里的预编译 so，改用 `androidComponents.onVariants`
在打包层剔除）。逐桶预算与依据在 [`tools/apk-budget.tsv`](../../tools/apk-budget.tsv)，
打 tag 时由 `tools/check_apk_budget.py` 核对（规则见 [scope.md](scope.md) 第三节第 3 条）。
代码里没有反射，`proguard-rules.pro` 只保 JNI 入口 `NativePty`。

同一天曾为容器面板引入 AndroidX / Material：不开压缩 5,634,872 字节、
开压缩 1,997,832 字节。按依赖准入规则（见 [roadmap.md](roadmap.md) 硬约束 1）
当天撤回，体积回到 526KB。这段记录留在这里是提醒：**一个面板的标准控件
就能让包体涨到四倍**，引入前先算。
**debug 变体不压缩**，实机取证时堆栈仍是原始类名。

**升级安装**：覆盖安装要求与已装版本同签名。debug 包与本工程 Release 包签名不同，互装会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，需先卸载（应用内的容器与设置会一并清空）。
