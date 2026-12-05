# 容器与镜像

## 运行模型

容器模式使用 PRoot：一个纯用户态工具，通过 `ptrace` 拦截系统调用并重定向路径，让容器进程看到一个独立的 `/`。容器内是 `uid=0`（假 root），可以 `apk add`、写 `/etc`，但**与 Android 共用内核**：没有独立 `/proc`，没有独立网络栈，不是内核级隔离。

Docker 后端作为备选实现存在（菜单 `容器运行时`），需要设备自带 root 与 `dockerd`，多数手机内核不支持，按实验性功能对待，原因见 [Docker 后端为什么不是默认](#docker-后端为什么不是默认)。

## 镜像与容器

镜像只是**模板**；创建容器时从镜像物化一份可写 rootfs，之后两者互不影响，与 docker 的心智模型一致。

```
files/container/
├── images/alpine-3.20/rootfs/     ← 镜像（只读模板）
├── containers/default/rootfs/     ← 容器（镜像的可写副本）
└── containers/default/home/       ← 挂到容器内 /root
```

从 v1.x 升级时，旧的 `container/rootfs` 会被改名成 `images/alpine-3.20/rootfs`（不重新解包），旧 `container/home` 的内容搬进默认容器。

全新安装时**在册容器与镜像都是空的**（rootfs 不随包分发）：第一次切到容器模式会弹引导——拉取 Alpine 镜像、或导入 tar；也可先在本地 shell 里操作。装好镜像后再由镜像创建容器，与 docker 的「先有镜像再有容器」一致。

镜像大小显示的是导入/拉取完成时缓存的值——统计目录大小要递归遍历数万个文件，不能放在 UI 线程。刚导入的立即可见；旧版本遗留的镜像首次打开显示「…」，后台补齐缓存后正常显示。

## 管理入口

两个入口能力完全一致：

- 菜单 → **容器管理**（或模式 chip →「容器与镜像…」）：图形界面；
- 菜单 → **容器管理控制台**：命令行界面，docker 语法子集。

### 图形界面怎么用

弹出的底部面板是一张**父子里表**：镜像是父，容器是子。容器只能由镜像创建，
这个关系直接摆在界面上，不用在两个列表之间对照。

```
容器与镜像                    控制台  完成
▼ alpine:3.21                    ⋯
    7.7MB · 1 个容器
    │ ★ c1                        运行中
▶ eclipse-temurin:17-jre         ⋯
    189MB · 无容器
              [＋]新建 [↓]拉取 [▤]导入 [⇄]换源
```

- **父行（镜像）**：`▶` / `▼` + 镜像名 + `大小 · n 个容器`。点整行展开/折叠
  它下面的容器；行尾 `⋯` 才进镜像属性页——两种意图分开，不会「想看属性结果
  把列表收起来了」；
- **子行（容器）**：缩进一级、左侧一条竖线，写容器名和运行状态（运行中为绿色）；
  当前活动容器的名字用绿色加粗区分，不加星号之类的标记。镜像名不重复写，上面那行就是；
- 没有容器的镜像箭头是 `▶`，点了也不展开；从「一个容器都没有」变成「有了」
  时自动展开，之后折还是展由你决定；
- 底部操作栏：`新建`（选镜像 → 起名 → 物化一份 rootfs）、`拉取`、`导入`、
  `换源`，四个动作都带图标——一行放四个全词太挤，图标接走前缀的视觉重量，
  文字只留动作词（图标规范见 [dev/internals/ui.md](dev/internals/ui.md#图标方案2026-11-28)）。
  后三个都是镜像侧动作，与控制台的 `pull` / `load` / `mirror` 等价；
  控制台另有标题栏的「控制台」入口；
- **点镜像的 `⋯` 或点任意容器进属性页**：属性分「只读」与「可写」两段，
  可写的行右侧有「修改 ›」、整行可点；
  - 容器只读：类型、状态、来源镜像、创建时间、rootfs 实际占用（后台统计）、
    存储路径、登录 shell（从 `/etc/passwd` 推，Debian 是 bash、Alpine 是 sh）、
    时区（含实际注入的 `<UTC+8>-8`）、固定挂载（`/root`、`/tmp`、`/dev /proc
    /sys`、`/sdcard` 各指向宿主哪里）、镜像声明的启动命令 / 工作目录 / 环境变量、
    镜像的标签（`org.opencontainers.image.*`）与声明端口 / 声明运行用户——后三项
    本应用**不用**，每行都写着「本应用不做端口映射 / 恒以 uid 0 启动」，纯粹是让
    你能看见镜像自己声明的样子（查来源、版本、许可证时用得上）；
  - 容器可写：**启动方式**（三种模式的摘要，点开就是启动配置对话框）、
    **绑定目录**（本容器条数 + 全局条数，点开该容器的绑定编辑器）；
  - 镜像只读：类型、大小、导入时间、被哪些容器引用、存储路径、**架构**
    （与本机是否一致）、**ENTRYPOINT / CMD / 工作目录 / 环境变量**、
    **标签（LABEL）、声明端口、声明运行用户**（同样标「本应用不用」）、登录 shell；
  - 镜像可写：只有「基于它新建容器 / 删除镜像」——镜像是只读模板，页面里写明
    这一点。「删除镜像」在有容器引用时直接置灰，不用点进去吃报错；
- 新建、拉取、导入、删除完成后列表就地刷新：数量、副标题、子行同步变；
- 点面板外空白处、按返回键或标题栏「完成」收起。

列表只放两行不是省事，是取舍：占用体积、路径、时间这些「偶尔要看、每次列出来
就是噪音」的信息挪进属性页，列表才扫得动。

```
images                     # 列出镜像
pull alpine:3.21           # Alpine 版本：从官方 CDN 拉 minirootfs（约 3MB）
pull debian:12             # 其余：从 Docker Hub 匿名拉取（gzip 层，几十 MB 起）
run --name web alpine:3.21 # 用镜像创建容器（不接管终端）
ps                         # 运行中的容器
ps -a                      # 全部容器
rm web                     # 删除容器（还有活会话时拒绝；活动容器删后自动落到剩余第一个）
rmi alpine:3.21            # 有容器在用时拒绝删除
load -i x.tar              # docker save 的层叠包
import x.tar 名:标签        # docker export 的扁平 rootfs
mirror                     # 查看拉取镜像源（hub / alpine 两路各自独立）
mirror hub docker.1ms.run  # 换 Hub 镜像源；mirror hub clear 恢复官方直连
mirror alpine mirrors.tuna.tsinghua.edu.cn/alpine
                           # 换 Alpine CDN 源；mirror alpine clear 恢复官方
info / version / help
```

`pull` 支持三类来源：Alpine 版本标签走官方 CDN 快路径（约 3MB）；Docker Hub
引用匿名拉取；`ghcr.io/owner/名` 这类公共 registry 直连匿名拉取（gzip 层，
几十 MB 起，边下边校验；Hub 镜像源只作用于 Docker Hub，不会代理第三方域名）。
大陆网络直连 `ghcr.io` 可能非常慢（实测 1–5 KB/s），可改填 GitHub 镜像域名，
例如 `ghcr.nju.edu.cn/owner/名`。
zstd 压缩的层不支持（拉取会明确报错），可 `docker save` 后用「导入镜像」；
私有仓库、带端口的自建 registry、digest 引用暂不支持。
**架构必须匹配手机**：很多镜像只发布了 x86-64（例如 `linuxdeepin/deepin`），
在 arm64 手机上会在开始下载前直接提示「该镜像发布的是 linux/amd64」，换源或
重试都不会变——只能用电脑 `docker save` 后导入，或换多架构镜像（`debian`、
`ubuntu`、`alpine` 这类都有 arm64）。
设计边界与镜像站鉴权细节见 [dev/pull-registry.md](dev/pull-registry.md)。

**镜像源（换源）**：Hub 与 Alpine 两路各自可配（菜单「镜像源设置…」或
`docker mirror`）。Hub 镜像站先匿名拉、401 时按应答的 `WWW-Authenticate`
realm 取 token（镜像站自报端点，不依赖 auth.docker.io），全匿名站
（dockerproxy 类）与带 token 站（1ms / daocloud 类）都覆盖。实测
（2026-11，官方直连被 DNS 污染的网络）：debian:12 经 dockerproxy.net
约 50s 拉完，busybox:1.36 经 docker.1ms.run 约 45s 拉完。
设置细节见 [dev/pull-registry.md](dev/pull-registry.md)。

`run -v /sdcard/Download:/mnt/dl ...` 支持绑定宿主目录，记到**该容器**的专属绑定
（不是全局，见下一节）；`docker info` 会分别报全局条数与当前容器的专属条数。

**不支持**：`build`、`commit`、`push`、`compose`、网络管理、端口重映射——这些必须有真 `dockerd` 或 NAT。

## 绑定目录：全局与专属

绑定的是宿主真实目录，容器内写入直接落到宿主文件上（共享，不是复制）。分两级：

| 级别 | 存在哪 | 谁生效 | 在哪改 |
|---|---|---|---|
| 全局 | `volumes` | 所有容器 | 菜单 → 容器 → 绑定目录 |
| 专属 | `volumes_<容器名>` | 只有这个容器 | 容器属性页 → 绑定目录（或控制台 `docker run -v`） |

启动时两份合并：全局在前、专属在后，**同目标路径的专属项覆盖全局项**（proot 后写的
`-b` 生效）。容器属性页的绑定对话框把两段列在一起——上方是本容器的（可删），
下方是全局的并标「全局（只读）」，点它只会提示去菜单改，免得在这里误删影响所有容器。

改完不会掐掉正在跑的容器：登记为「待应用」（状态行显示条数），下次启动该容器或
在菜单 → 会话 → 应用变更并重启 里生效。宿主路径不存在时该条在启动时被跳过
（proot 会以 `can't bind` 直接退出），列表里用 ⚠ 标出原因。

## 启动配置：进容器时执行什么

容器详情页（点容器行）的「可写」段里有「启动方式」一行，点它打开启动配置。三选一：

| 方式 | 起什么 | 适用 |
|---|---|---|
| 登录 shell（默认） | 发行版 `/etc/passwd` 里 root 的 shell，`-l` 登录 | 当开发环境用 |
| 按镜像启动 | 镜像声明的 `ENTRYPOINT` + `CMD` | 服务类镜像（nginx、redis）：进来就是它本来的启动命令 |
| 自定义命令 | 你写的一行，用登录 shell `-lc` 执行 | 每次进来先 `cd` 到项目、先 `source` 环境 |

同一页还能填**工作目录**（默认 `/root`，即绑定到宿主的那个 home）与**环境变量**
（每行一条 `KEY=VALUE`，启动时用 `/usr/bin/env -i` 注入）。改动在**下次打开该容器
会话**时生效，正在跑的会话不重启。

从命令行建容器时这几个参数也能给，而且会**记成启动配置**（不再是「忽略」）：
`docker run -e K=V -w /srv IMAGE 命令…`。镜像的 `ENTRYPOINT` / `CMD` / `WorkingDir` /
`Env` 在拉取或导入时就已采集（`images/<镜像>/config.txt`），所以「按镜像启动」不
需要联网也不需要你再抄一遍命令。

几点要知道：

- **这不是 `docker run -d`**：容器里跑的还是前台进程，进程退出会话就结束，没有
  重启策略、没有 healthcheck、没有日志收集；`daemon off;` 那类 CMD 正好适配。
- 镜像里的 `User` 不生效（proot 恒以假 root / 应用 uid 运行），所以以 `USER nginx`
  结尾的镜像会以 root 身份跑。
- 镜像 Env 只在「按镜像启动」时注入；登录 shell 与自定义命令只用终端固定的那几个
  （`PATH` 等），否则镜像里写死的 `PATH` 会把 `/usr/local/bin` 盖掉。
- **时区**：启动时按手机时区注入 `TZ`。镜像带 tzdata 就用区名（夏令时正确），
  没有就用固定偏移，区名放尖括号（东八区 `<UTC+8>-8`，`date` 打印 `UTC+8`）——
  精简镜像里 `date` 不再是 UTC，但不会跟随夏令时。尖括号不能省：实测 `TZ=UTC-8`
  会把时间算对、却把缩写打印成 `UTC`，日志里看起来像差了 8 小时。

## 容器内没有 docker 命令

容器内不存在任何 docker 命令：管理动作（拉镜像、建删容器、换镜像源）都在
App 的管理界面或控制台里做，容器里只跑你的程序。曾考虑过在容器内放转发
脚本、经文件信箱转发命令给 App 的方案，因与镜像自带 docker 同名冲突等
代价放弃，取舍记录见 [dev/internals/container.md](dev/internals/container.md#容器内为什么不提供-docker-命令)。

## 端口：同端口直通，不做映射

容器内的服务对整个 Android 系统可见。PRoot 只做 ptrace 路径重定向，容器进程就是本应用的普通进程，与系统共用同一个 network namespace、同一张 `lo`、同一个 `wlan0`——没有 veth、没有 NAT、没有 iptables。容器内 `listen 0.0.0.0:8080` 后，手机浏览器访问 `http://127.0.0.1:8080` 即是该服务；绑 `0.0.0.0` 时同一局域网的设备也能连（路由器开启 AP 隔离则不通）。

`run -p` 只接受**同端口直通**（`8080` 或 `8080:8080`）。声明会保存下来，并在容器创建后输出访问指引；`-p 8080:80` 这类重映射在创建时即拒绝，而不是运行后静默连不上——两条后端都没有 NAT，无法兑现的映射不如提前说明。低于 1024 的端口需要 root 模式：容器内的假 root 实为应用 uid，绑特权端口会 `EACCES`。

端口声明只用于展示，不参与启动参数拼装。

## 会话保活

存在活着的终端会话时，应用会拉起前台服务并持有部分唤醒锁（`SessionService`，`specialUse` 类型）。否则 Android 12+ 的 cached app freezer 会在切后台后把整个进程 `SIGSTOP`：容器里的服务还在，但不再应答。

会话全部结束后服务自动停止。不做常驻守护，不做开机自启。通知权限未授权时服务照常工作，只是通知不可见。

## Docker 后端为什么不是默认

在手机上运行真 Docker Engine 需要内核开启 namespace/cgroup/overlayfs，且
启动 `dockerd` 需要 root；多数手机厂商内核没有开启这些选项，`dockerd` 起不来。
因此默认使用 PRoot（纯用户态、验证过的路线），Docker 后端按实验性功能对待：
探测失败会明确报错并提示切回，不会假装可用。后端抽象与固定 host 网络的
工程取舍见 [dev/internals/container.md](dev/internals/container.md#docker-后端抽象)。

要在手机上获得真正的 Docker 支持，前提是设备运行带 namespace 的内核，属于 ROM 层面的改动。

## 相关实现细节

proot 启动参数、Android 专属前提（`exec` 权限、`extractNativeLibs`、`PROOT_LOADER`）见 [dev/internals/container.md](dev/internals/container.md#容器启动)。
