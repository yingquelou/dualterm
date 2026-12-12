# 构建与发布

## 环境

JDK 17、Android SDK（compileSdk / targetSdk 36）、Build Tools 36.0.0、NDK 28.2.13676358、CMake 3.22.1、AGP 8.13.2、Gradle 8.14.8。AGP 与应用配置见 `app/build.gradle`。

> **版本链为什么钉死**：AGP 8.x 硬性要求 JDK 17（AGP 7.x 才用 11），Gradle 8.14.8 是修掉 8.7 那一批已公开安全公告的 8.14 末版；AGP 8.2 只支持到 API 34，要 `compileSdk 36` 必须升 8.13。JDK 只需 17，**不钉补丁版**：3.14.1 时试过钉到 17.0.2 并复验，CI 的 dex 与未钉时逐字节相同。
>
> 要留意的是**跨平台差**：同一份源码，本机（Windows + Oracle 17.0.2）与 CI（Linux + Temurin 17）构建出的包稳定差约 564 字节，集中在 dex（未压缩 1,068、压缩后 551），另有 lib 两桶各 8 字节。`apk-budget.tsv` 按本机记账，CI 因此落在预算内；差异成因尚未归因（补丁版已排除），见 [decisions 第 42 节](decisions/2026-12.md)。

**16KB 页对齐**：Android 15+ 有 16KB 内存页设备，ELF 的 `PT_LOAD` 必须按 0x4000 对齐，否则 so 加载失败。NDK r28 默认已按 16KB 链接，`app/src/main/cpp/CMakeLists.txt` 又显式加了 `-Wl,-z,max-page-size=16384` 双保险。发布前用 `python3 tools/check_16k_align.py <apk>` 校验（CI 也有同一步）；注意 `useLegacyPackaging true` 下决定因素是 ELF 内的 `p_align`，不是 zipalign 的条目偏移。

## 构建

```bash
# 1. 打开工程
#    Android Studio → Open → dualterm/（首次 Sync 会提示安装 NDK 与 CMake，同意即可）

# 2. 准备容器运行时（只影响容器模式；不跑也能编译，本地模式照常可用）
powershell -ExecutionPolicy Bypass -File scripts\fetch-runtime.ps1     # Windows
bash scripts/fetch-runtime.sh                                          # Linux / macOS / Git Bash
#    → proot / loader / 依赖库 落进 app/src/main/jniLibs/<abi>/
#    → rootfs pack 默认不下载、不进包：镜像由应用内 docker pull / 导入 tar 获得
#      需要离线调试包时显式 WITH_ROOTFS=1 再跑脚本，Alpine minirootfs 才会落到
#      app/src/main/assets/runtime/rootfs-<abi>.pack

# 3. 出包（唯一入口：tools/build.sh，自己把 JDK / 缓存 / SDK 指好）
bash tools/build.sh debug          # → app/build/outputs/apk/debug/app-debug.apk
bash tools/build.sh release        # → app/build/outputs/apk/release/app-release.apk
bash tools/build.sh clean          # 只清 app/build，不动 .toolchain 里的缓存
```

运行时脚本默认准备单一 ABI（脚本参数可指定 `arm64-v8a` / `armeabi-v7a` / `x86_64`）；
发布流水线只准备两个真机 ABI（见下文「流水线四件事」）。

**为什么不用 `./gradlew` 直接跑**：构建需要 `JAVA_HOME`、`GRADLE_USER_HOME`、
`ANDROID_HOME` 三个变量，漏掉 `GRADLE_USER_HOME` 这一个，wrapper 就会去
`services.gradle.org` 下 Gradle 8.14.8（130MB），AGP 8.13.2 等插件也会重新联网解析。
网络受限时**不报错、十几分钟没有一个字**——2026-12-06 实测过：15 分钟只下到 14MB
（`~/.gradle/wrapper/dists/gradle-8.14.8-bin/*/gradle-8.14.8-bin.zip.part`），编译一步
都没走，人却以为「这台机器编译变慢了」。

`tools/build.sh` 做四件事：定位 JDK 17 / 暖缓存 / SDK；**核对分发包与 AGP 是否真的
在缓存里**（不在就当场停下，不让你白等）；默认加 `--offline`（本仓库零第三方依赖、
版本全固定，联网只在首次拉分发和插件时有用）；每 30 秒打一行心跳，长时间无新增输出
时一眼能判断是不是在联网。

`gradlew` 本身也加了同一道预检：`GRADLE_USER_HOME` 里没有本次要用的分发包时直接
退出并打印两条出路（`tools/build.sh` 或 `DT_BUILD_ONLINE=1`）。CI 用 `CI` 变量跳过
这道闸，显式联网用 `DT_BUILD_ONLINE=1` 跳过。

> 换机器或清过缓存后第一次构建仍需要联网把分发与依赖拉全：`DT_BUILD_ONLINE=1 bash tools/build.sh debug`。
> `.toolchain/` 不进版本库。`ANDROID_HOME` 取 `local.properties` 的 `sdk.dir` 或 `ANDROID_HOME` 环境变量。

## 测试

桌面回归九套、真机冒烟与人工手测的分工、跑法与结果归档，统一在 [testing.md](testing.md)。
发布流水线在打包前会跑全九套桌面回归，任一失败即中止。

## 发布

`.github/workflows/release.yml` 负责发版。推送 `v*` tag 即出包并创建 Release：

```bash
git tag v3.6.0
git push origin v3.6.0
```

也可在 Actions 页面手动 `Run workflow` 并填入 tag；勾选 `dry_run` 时只构建并上传 artifact，不创建 Release，用于验证构建链。

流水线四件事：

1. 用 `scripts/fetch-runtime.sh` 拉两个真机 ABI（`arm64-v8a` / `armeabi-v7a`）的 proot
   运行时（二进制不入库，见 `.gitignore`；不拉就会产出「能安装、但容器模式一进就报缺
   运行时」的包）。正式包不含 `x86_64`，那份只在 debug 旁路包里，故流水线不必拉。
   rootfs 不进包，镜像由用户在应用内 `docker pull` / 导入 tar 获取
   包的版本在脚本顶部钉死（`PROOT_VERSION` / `LIBTALLOC_VERSION` / `LIBSHMEM_VERSION`），
   Termux 索引里的文件对不上就停下报错。升级运行时是显式动作：改版本号、换 `jniLibs`、
   按新体积重记 `tools/apk-budget.tsv`，见
   [decisions 第 37 节](decisions/2026-12.md)
2. 跑九套桌面回归：EmuTest / TarTest / ImportTest / RegistryTest / SecTest / PortsTest /
   KbdTest / CfgTest / PathTest
3. `assembleRelease`，产物重命名为 `dualterm-<版本>.apk`，并附 `SHA256SUMS` 与
   `BUILDINFO.txt`（由 `tools/make-buildinfo.sh` 生成：commit / tag / worktree 是否干净 /
   JDK / Gradle / platform / build-tools / NDK / APK 摘要 / 两个 ABI 的 proot 指纹）。
   审核方与半年后的自己都要用它确认「这份 APK 的出处」；worktree 为 dirty 时说明
   同一 commit 也无法复现
4. 校验 APK 内两个 ABI 的 `libproot.so` 都在，缺失即失败；同时**反向**校验包里没有
   `lib/x86_64/`（正式包不该有，出现说明 `build.gradle` 的 `onVariants` 被删了）；
   并用 `tools/check_16k_align.py` 校验 64 位 so 的 `PT_LOAD` 16KB 页对齐，不合格即失败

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
