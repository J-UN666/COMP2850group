# Campus Clubs

COMP2850 G14 的校园社团活动发布与报名项目。组织者提交活动，老师审核发布，学生查找活动并报名，管理员负责账号与社团管理。页面使用 Pebble 生成，所有表单由 Ktor 处理，业务数据保存在本地 H2 数据库。

## 本地启动

从项目根目录运行。首次运行时，课程的 Kotlin Toolchain 启动脚本会下载所需工具和依赖。JetBrains 启动脚本的许可见 [Apache 2.0](LICENSE-kotlin-toolchain.txt)。

| 终端 | 启动命令 |
| --- | --- |
| Windows PowerShell | `.\run.bat` |
| Windows 命令提示符 | `run.bat` |
| macOS 或 Linux | `./run` |

启动后，学生、组织者、老师和管理员都从同一个网页登录。活动时间和报名截止时间统一使用中国时间。 [打开 Campus Clubs](http://localhost:8080)

### 首次启用管理员

每份数据库只需创建一次管理员。已有活动和报名的数据库也可以启用。若应用正在运行，先停止应用，再从项目根目录运行对应的一组课程演示命令。

**Windows PowerShell**

```powershell
$env:CLUB_ADMIN_ACCOUNT = 'admin'
$env:CLUB_ADMIN_PASSWORD = 'CampusDemo26!'
.\run.bat
```

**Windows 命令提示符**

```bat
set "CLUB_ADMIN_ACCOUNT=admin"
set "CLUB_ADMIN_PASSWORD=CampusDemo26!"
run.bat
```

**macOS 或 Linux**

```sh
CLUB_ADMIN_ACCOUNT=admin CLUB_ADMIN_PASSWORD='CampusDemo26!' ./run
```

打开登录页，用 `admin` 和 `CampusDemo26!` 登录后，默认进入 **Administration**（`/admin`）。账号保存在 `data/clubs.mv.db` 中，以后使用同一份数据库时，直接运行上面的普通启动命令即可。 [打开登录页](http://localhost:8080/login)

如需自定义初始凭据，账号可以使用 1 至 32 个英文字母、数字、点、下划线或连字符，以字母或数字开头。密码长度为 12 至 128 个字符。

## 演示账号

| 角色 | 演示账号 |
| --- | --- |
| Student（活动参与者） | `20260001` 或 `20260002` |
| Teacher（活动审核者） | `teacher` |
| Organiser（活动发布者） | `organizer`（吉他社）、`sports`（篮球社）或 `chess`（棋社） |
| Administrator（系统管理员） | `admin`（需先完成首次启用） |

演示密码均为 `CampusDemo26!`。应用使用本地演示账号模拟校园登录。

全新数据库会预置棋社账号和带封面的 Chess night for beginners 活动。使用已有数据库时，已发布的 Chess Club 活动也会显示同一张封面。

## 管理员后台功能

- 在 **User accounts** 中创建或编辑账号，可以分配 **Student**、**Teacher**、**Organiser** 或 **Administrator**。选择 **Organiser** 后，使用 **Club to represent** 指定这个账号代表的社团。修改角色会更新访问权限，已有活动和报名记录会保留。更换所属社团后，新活动使用新的社团，先前提交的活动仍归原社团。
- 管理员可以管理其他管理员账号。当前登录的管理员账号会保留自身权限。
- 在 **Clubs** 中创建或重命名社团。

两个列表的 **Delete** 都会先打开确认页。确认后，后端在一个数据库事务中清理关联内容。

- 删除账号会清理该账号的报名、站内消息、公告和提交的活动，以及这些活动的报名和消息。
- 删除社团会清理该社团的活动、公告，以及这些活动的报名和消息。原属该社团的组织者账号会解除社团归属，可以在后台重新分配。

## 演示流程

1. 用 `organizer` 提交一项未来的活动。活动标为 Pending review。
2. 用 `teacher` 打开待审列表。驳回时填写原因，组织者可以修改后再提交。批准后学生才能在活动列表中看到它。
3. 用学生账号搜索活动，打开详情并确认报名。登录后可以从活动详情页下载二维码。访客扫码可直接查看已发布活动的详情，点击 Sign in to register 并登录后会回到同一活动确认报名。
4. 在 My registrations 查看报名、设置提前 1 小时、3 小时或 1 天提醒，也可以在截止前撤回。提醒时间到达后，打开或刷新活动列表或 My registrations 就能看到站内提醒。
5. 切回组织者查看名单，再修改时间、地点或名额，或取消活动。已报名学生可以在 My registrations 查看变更消息。组织者也可以发布社团公告。

用手机扫码时，将二维码基址设为运行服务器的电脑在同一网络中的地址。例如电脑的局域网地址是 `192.168.1.20` 时，在 macOS 或 Linux 上用以下命令启动。

```sh
CLUB_BASE_URL=http://192.168.1.20:8080 ./run
```

Windows 命令提示符下先运行 `set CLUB_BASE_URL=http://192.168.1.20:8080`，然后运行 `run.bat`。二维码由 ZXing 生成，PNG 里只包含活动详情链接。在同一台电脑演示时，默认的 `http://localhost:8080` 即可。

## 运行测试

macOS 或 Linux 运行 `./kotlin test`，Windows 运行 `kotlin.bat test`（PowerShell 中使用 `.\kotlin.bat test`）。路由测试使用 Kotest 和 Ktor 的 `testApplication`，各自连接独立的 H2 内存数据库。测试覆盖并发报名、文件数据库持久化、管理员权限、级联删除和已删除账号的旧会话失效。

## 项目结构

| 路径 | 职责 |
| --- | --- |
| `module.yaml`、`libs.versions.toml` | 课程 Kotlin Toolchain 的项目和依赖配置。 |
| `src/Application.kt` | 启动 Netty，连接数据库，安装插件并注册路由。 |
| `src/Authentication.kt` | 学号和密码表单登录、会话 Cookie、扫码登录后的返回地址。 |
| `src/Routing.kt` | 活动列表、搜索筛选、详情、报名、二维码、个人报名与公告页面。 |
| `src/ManagementRoutes.kt` | 组织者的活动与公告表单，教师审核页面与操作。 |
| `src/AdminRoutes.kt` | 管理员后台、账号与社团表单、删除确认和权限校验。 |
| `src/Models.kt` | 用 Kotlin 数据类和枚举表示活动、角色、报名及活动状态。 |
| `src/Tables.kt`、`src/ClubDatabase.kt` | Exposed 表定义、初始化、查询和事务。 |
| `resources/templates/`、`resources/static/` | Pebble 页面、共用布局及 CSS。 |
| `test/` | 路由、角色权限、二维码、报名边界及持久化测试。 |

例如学生点击 Confirm registration 后，浏览器提交表单到 `POST /events/{id}/register`。路由从会话识别学生，并将活动编号和资格确认交给 `ClubDatabase.register()`。数据库写入完成后，Ktor 跳转到 My registrations 并显示结果。

## 数据库

应用启动时用 `Database.connect` 连接嵌入式 H2，默认数据文件是 `data/clubs.mv.db`。它由 H2 自动生成，供本项目单个应用进程使用。首次运行时，`SchemaUtils.create` 按 `Tables.kt` 建表，并写入演示账号、社团、活动和一条公告。重启时读取同一份数据文件，已有的账号和活动会保留。

| 表 | 关键字段与关系 |
| --- | --- |
| `clubs` | 社团 ID 为主键，社团名称唯一。已有活动的封面随社团 ID 保留。 |
| `users` | 学号或教职工账号为主键。记录角色、所属社团及带盐的 scrypt 密码哈希。 |
| `events` | 活动 ID 为主键，关联社团和提交者。保存时间、地点、参加条件、容量、截止时间、审核状态和驳回理由。 |
| `registrations` | 活动 ID 与学生账号组成复合主键。保存报名是否有效和提醒提前量。撤回会停用该行，重新报名时复用该行。 |
| `announcements` | 保存发布者、社团、标题、内容与发布时间。 |
| `messages` | 关联学生和活动，保存活动变更或取消的站内消息。 |

剩余名额由活动容量减去当前有效报名数算出。报名事务先锁定活动行，再检查审核状态、截止时间、是否重复和剩余容量，最后写入报名。这样两个学生同时报名时，只有一个能拿到最后一个名额。修改或取消活动与对应的站内消息也在同一个事务里提交。

会话保存在运行中的应用进程里。浏览器重开后可继续使用有效会话，服务重启后需重新登录。活动数据、报名、提醒设置与站内消息随 H2 文件保留。出于课程演示需要，二维码生成使用单独的 ZXing 依赖，其余主要写法对应课程的表单、模板、登录、数据库和测试章节。

- [COMP2850 Kotlin Programming](https://comp2850.github.io/kotlin-guide/)
- [Ktor 路由与模板](https://comp2850.github.io/ktor-guide/ktor/templates/)
- [Exposed SQL DSL](https://comp2850.github.io/ktor-guide/db/sql-dsl/)
- [Ktor 登录会话](https://comp2850.github.io/ktor-guide/auth/sessions/)
