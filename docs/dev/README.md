# 开发文档

面向改代码的人。文档按**「读的人要做什么」**分成四类，每类只放一件事：

## 索引

| 文档 | 一件事 | 什么时候读 |
|---|---|---|
| [scope.md](scope.md) | 什么性质的事不能做，判断新需求的三问，工程硬约束 | 提新功能、想加依赖、想换运行时之前 |
| [roadmap.md](roadmap.md) | 还没做的事，每项带「什么条件下重开」 | 想开工一件新事；想知道某件事是否已被否掉 |
| [decisions/](decisions/README.md) | 每项决策当时的依据与被否方案 | 想改一个已有结论；不理解某处为什么这么写 |
| [internals/](internals/README.md) | 现在是怎么实现的，按子系统分六份 | 动某块代码之前 |
| [testing.md](testing.md) | 三层测试怎么跑、工装、结果记在哪 | 改完要验；CI 红了 |
| [verification/](verification/README.md) | 哪台设备上验证过什么，数字与命令 | 判断某功能是否真的可用；复核旧结论 |
| [manual-test.md](manual-test.md) | 待手测的逐项步骤与预期 | 发版前；改了输入/键条/菜单 |
| [building.md](building.md) | 环境、构建、发布流水线、签名与换签名代价 | 出包；配 Secrets；核对签名 |
| [performance.md](performance.md) | 帧预算、吞吐、内存的实测基线 | 改渲染/解析/存储；怀疑掉帧 |
| [pull-registry.md](pull-registry.md) | 镜像拉取的设计定稿（已实现）与错误分类 | 改 registry 逻辑、加镜像源 |
| [distribution.md](distribution.md) | 各分发渠道的门槛与取舍 | 想换个渠道发；有人问「为什么不上架」 |

用户文档在上一层：[usage.md](../usage.md)、[containers.md](../containers.md)、
[limitations.md](../limitations.md)。README 是入口，不承载细节。

## 写作规约

最常见的技术债不是写错，是**写在了错的文件里**，于是同一件事有两份说法，一年后
不知道哪份是真的。新增内容先查这张表：

| 想写…… | 写到 | 不要写到 |
|---|---|---|
| 现在怎么实现、有哪些坑 | `internals/<子系统>.md` | roadmap、decisions |
| 为什么选 A 不选 B、否掉了什么 | `decisions/<年月>.md` + 索引登记 | internals（那里只讲做法） |
| 还没做、什么条件下做 | `roadmap.md` 的清单 | decisions（那里是已决的） |
| 什么性质的事一律不做 | `scope.md` | roadmap（那里是可能做的） |
| 某天在某台设备上验了什么 | `verification/<年月>.md` | manual-test、decisions |
| 待手测的步骤与预期 | `manual-test.md` | verification（那里是已测的） |
| 怎么跑测试、工装怎么用 | `testing.md` | building（那里只讲出包） |
| 发版流程、签名、Secrets | `building.md` | testing |
| 用户会碰到什么、怎么操作 | `../usage.md`、`../containers.md` | dev/ 下任何文件 |
| 用户会撞上什么边界 | `../limitations.md` | internals（那里解释成因） |

三条硬规矩：

1. **一处一说**。同一结论在别处只用链接，不复制正文。两份正文必然漂移。
2. **数字带出处**。写「1.65ms」「554,104 字节」要能追到哪台设备、哪条命令、哪个 tag。
   追不到的数字不要写。
3. **标题给结论**。决策类标题写成「主题 —— 结论（日期）」，让人不用点进去就知道答案。

新增内容落在哪一节也有规矩：

4. **归类，不追加**。新发现、新解决的东西先问「这是哪一类」，接在同类的子条目 / 子节
   后面；确实没有同类才新建一节，新建时给它一个能长期吃下同类问题的标题（不是
   「某天某问题」「补充说明」）。文件末尾不是堆放区——一路往后追加的结果是同主题的
   结论被时间打散，半年后「CRLF 为什么会炸容器」要翻三个月的记录才找得到。
5. **时间线是例外**。`verification/<年月>.md` 本身就是按时间记的，新一轮就往后接；
   但要接在「同一主题的上一轮」后面，而不是不管主题一律压到文件末尾。

体量上，单个文件超过 300 行就该考虑按主题拆目录（`internals/`、`decisions/`、
`verification/` 都是这么来的）；拆完在目录的 `README.md` 里给索引表，别让读者自己猜。
