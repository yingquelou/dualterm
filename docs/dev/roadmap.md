# 待办与在评

只管**还没做的事**。已完成的决策与论证在 [decisions/](decisions/README.md)，
什么性质的事根本不做在 [scope.md](scope.md)。

## 清单

每项都带「重评触发」——条件没出现就不要重开，出现了按 [scope.md](scope.md)
的三问走一遍再立项。

| 条目 | 状态 | 重评触发 | 成本量级 | 依据 |
|---|---|---|---|---|
| 镜像拉取的后台服务（FGS `dataSync`） | 缓做 | 累计 ≥2 次「切出/锁屏导致拉取被杀」；100MB+ 导入成常态；出现其它需 App 代办的长任务 | 1 周：FGS + 通知渠道 + 权限降级 + 进程级任务注册表 + UI 重附着 | [decisions 第 12 节](decisions/2026-11.md) |
| 应用菜单 Material 化 | 本轮不动 | 确实需要 Material You 动态取色，或需要标准 Material 对话框/输入控件 | 大：主题全局迁移 + 菜单 + 十余处对话框 + 键条 40dp 与 MaterialButton 48dp 冲突 + 体积复测（曾 +1.4MB） | [decisions 第 16 节](decisions/2026-11.md) |
| F-Droid 主库（无容器 flavor 探路） | 不做 | F-Droid 政策给预编译二进制开出正式通道 | 小，但是阉割：同一份源码两个功能集 | [distribution.md](distribution.md) |
| F-Droid 主库方案 B（构建期自编 proot） | 不做 | 同上，且上游工具链稳定到不必每次跟 | 周级：waf 交叉编译 + Termux 补丁 + 跟上游 | [distribution.md](distribution.md) |
| IzzyOnDroid 提交 | 待发 | 前置是 UI 多语言（见 [decisions 第 34 节](decisions/2026-12.md)）；素材已就绪，做完第 1、2 步即可发 issue | 一次提交 | [distribution.md](distribution.md) |
| GitHub Pages 启用 | 待仓库操作 | — （`build_type=workflow` 未设，站点仍是 404） | 一次 API 调用 | [decisions 第 23 节](decisions/2026-12.md) |
| Play 版（砍容器 + 改 SAF） | 不做 | Play 成为目标用户的主要来源 | 换产品：功能阉割 + 全盘存储申报 + 个人号 12×14 天测试 | [distribution.md](distribution.md) |
| 国内商店 / 酷安上架 | 不做 | 企业主体、软著、APP 核准、备案齐备 | 资质成本远高于分发收益 | [distribution.md](distribution.md) |
| root 下的 chroot 快路径 | 缓做 | 出现真实的性能投诉 | 一套并行分支与支持面，且打破「不做内核级隔离」 | [decisions 第 24 节](decisions/2026-12.md) |
| QEMU 插件（跑 x86-only 镜像） | 缓做 | 有明确的 x86-only 镜像需求 | 5–20× 减速，每架构 10MB+ 翻译器，与体积取向相反 | [decisions 第 24 节](decisions/2026-12.md) |
| 容器增量导出/收回（base 镜像 + 变更层） | 缓做 | 「换机/重装要带走容器」或「容器把手机空间吃满」成为真实诉求 | 周内：`copyTree` 保留 mtime + 建 base 索引 + tar writer + 导入校验 | [decisions 第 26 节](decisions/2026-12.md) |
| 容器 home 迁到外置存储（数据面解离） | 缓做 | 有大数据量需求，且用户接受 FUSE 限制（无硬链接、权限位受限、无 socket） | 半天 + 警告与一键回退 | [decisions 第 26 节](decisions/2026-12.md) |
| 脏行跟踪 / 双缓冲 | 不做 | 出现掉帧的实际证据，且测量定位到绘制 | 绘制占帧预算 6%~12%，收益上限小 | [performance.md](performance.md) |
| 输出里的纯文本 URL 点击打开 | 不做 | 出现「终端里点不开链接」的密集反馈 | 小：识别 + 长按菜单打开；但复制已够用，收益低于误触成本 | — |

其余已判不做、且没有翻案条件的（双击选词、放大镜、scrollback 落盘、多窗口独立视口、
终端间直达、Intent 外部调用、协议缺口等 19 项）在
[decisions 第 11 节](decisions/2026-11.md) 的归档表里，防止旧题重议。

## 归档规则

1. **立项**：先在本文清单加一行（条目 / 触发条件 / 成本量级）。
2. **评估完**：完整论证写进 `decisions/<年月>.md`，在 [decisions/README.md](decisions/README.md)
   的索引表登记一行，本文清单保留一行指针。
3. **做完**：结论移入 [scope.md](scope.md) 的边界表（若改变了边界），本文删行；
   实现说明写进 [internals/](internals/README.md)，验证记录写进 [verification/](verification/README.md)。
4. **判不做**：有翻案条件的留本文；没有的移进 `decisions` 第 11 节那类归档表。

一句话：**本文只放「可能做」，decisions 放「为什么」，scope 放「能不能」。**
