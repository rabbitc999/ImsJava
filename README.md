# 面向多角色协同的 Java 信息管理系统

一套可以直接改造成各类业务系统的信息管理底座，自带毕业论文全过程管理示例。管理端、教师端、学生端共用一套服务端与数据库，既能分开访问，也能在同一个入口按身份登录。

界面上的显示名称由 `i18n/zh_cn.toml` 的 `project.name` 控制，默认「信息管理系统」，示例系统侧边栏显示「毕业论文全过程管理」，因此用户看到的页面不会出现实现技术字样。

演示数据来自完整的毕业论文业务库，包含 1177 名学生、1177 篇论文、131 名教师与 45 个班级，姓名按性别匿名化处理，论文题目、专业与师生对应关系保持不变。学生用学号登录，教师用教师账号登录，首次登录会直接引导设置密码。

## 能做什么

- 管理端维护基础字典、师生档案、届别与班级、过程节点、评分比例、评分窗口、师生分配、问卷与试卷、支付与邮件设置，以及操作审计。
- 教师端查看所带学生、审核过程材料、录入成绩、出题与分享试卷、评阅答卷、查看学生给自己打分的平均分，并使用入口内助手。
- 学生端按节点提交开题报告、中期检查、初稿、修改稿与定稿，查看审核意见与成绩，评价指导老师，在线答题，购买查重与装订等服务，并使用入口内助手。
- 管理员、教师、学生是三个独立的账号集合。单实例固定在同一入口按身份登录，根页面选择登录身份后输入账号和密码；管理员不提供注册，学生支持邮箱验证注册。
- 所有界面文案集中在 `i18n/` 目录，改项目名、导航与提示语不需要改代码；默认中文，附带英文包用于切换示范。
- 密码不由管理员查看或设置，管理员只能清空；用户凭邮箱验证码自行设置或重设密码。
- 在线支付支持模拟模式和真实通道配置。模拟模式生成局域网二维码，手机扫码确认后自动跳回结果页，方便答辩演示。
- 数据访问层提供三套通用映射文件，分别适配 PostgreSQL、MySQL 与 SQLite；包名默认 `com.rabbitc.ims`，可用脚本一键迁移。
- 内置缓存与事件消息脚手架，可按需启用 Redis 与 RabbitMQ；未部署外部服务时自动回退到内存实现，运行支撑状态页可查看当前后端。

## 技术栈

- 后端：JDK 22、Spring Boot 3.4.5（`spring-boot-starter-web`、`spring-tx`）、MyBatis Spring Boot Starter 3.0.4；Maven Wrapper 构建，打包为单个可执行 jar。
- 数据访问：`src/main/resources/mapper/` 下提供 PostgreSQL、MySQL、SQLite 三套通用 Mapper XML，SQL 标识符来自 `ModelMeta` 白名单并按方言转义，业务值一律参数绑定；HikariCP 管理连接池，JDBC 驱动覆盖三种数据库。
- 认证与基础设施：手写认证拦截器配合 PBKDF2-HMAC-SHA256 密码哈希与 HMAC-SHA256 令牌，Jackson 处理 JSON，SLF4J 记录日志，toml4j 读取配置；`com.rabbitc.ims.infra` 提供缓存与事件总线抽象，配套 Spring Boot Data Redis 与 Spring Boot AMQP 依赖；未使用 Spring Security、Spring Data JPA 或 Lombok。
- 前端：原生 TypeScript + Vite，页面结构写在 `web/shared/templates/*.tmpl` 并由轻量模板引擎渲染；`web/vue-shell/` 仅作可选页面模板示例，不替换主界面。

## 快速开始

前置需要 JDK 22 并设置 `JAVA_HOME`，以及数据库；仓库自带 Maven Wrapper，无需本机安装全局 Maven。默认配置见 `config.toml`，数据库口令与签名密钥可通过环境变量覆盖，不要写进仓库。

```bash
# 1. 配置数据库连接（按本机实际情况修改 config.toml 或设置 DATABASE_URL）
# 2. 一次性导入示例数据（会清空当前业务表）
bash seed.sh          # Windows PowerShell 用 .\seed.ps1

# 3. 构建并启动服务
bash run.sh           # Windows PowerShell 用 .\run.ps1
```

单实例只在 `http://127.0.0.1:8080` 提供一个入口，打开根页面选择登录身份后分别进入管理员 `/admin/`、教师 `/teacher/`、学生 `/student/`；`merge_mode` 固定为 `"all"`，设置其他值或 `IMS_MERGE_MODE` 都不改变运行方式。初始管理员账号 `admin`、密码 `123456`，首次部署后请尽快修改。

演示种子文件位于 `seeds/dissertation_seed.sql`，已经匿名化处理，姓名、邮箱与联系电话均为示例值。示例数据导入是一次性操作，不会随服务启动自动执行。需要重置演示数据时显式运行 `seed.sh` 或 `seed.ps1`，脚本内写明预计耗时：首次运行含编译约 10～60 秒，纯数据导入通常 2～10 秒。

## 文档

- [使用指南](doc/01-使用指南.md)：三端登录、首次设密、论文流程、问卷、试卷、支付与常见问题
- [开发指南](doc/02-开发指南.md)：工程结构、模型驱动、接口约定、前端与扩展方式
- [技术说明](doc/03-技术说明.md)：上下文组织、权限判定、计分规则、语句构建与容错等实现细节
- [示例系统说明](doc/04-示例系统说明.md)：毕业论文示例的数据口径、状态规则与各端功能
- [部署与配置](doc/05-部署与配置.md)：配置项、一键脚本、数据导入、日志与多语言
- [接口清单](doc/06-接口清单.md)：管理端、教师端与学生端开放接口
- [文档索引](doc/00-索引.md) · [协作规则](AGENTS.md)

## 测试

```bash
./mvnw -B -ntp clean test package
npm --prefix web run typecheck
npm --prefix web/teacher run typecheck
npm --prefix web/student run typecheck
npm --prefix web/vue-shell run typecheck
```

服务端测试共 93 项，覆盖方言与通用映射、密码哈希、令牌与权限、模型元数据、通用增删改查、毕业论文、用户侧认证与归属隔离、问卷与试卷、支付与助手、缓存与事件总线降级、配置加载、种子解析与 Web 中间件，使用本地临时数据库运行，不依赖外部数据库服务。前端类型检查与构建命令与 `imsRust` 一致。

需要迁移包名时执行 `python scripts/rename_package.py com.rabbitc.ims com.xiaoming.hotel`，脚本会同步移动源码目录并替换包声明、导入与映射文件命名空间，不改动前端。

## 许可证

本项目以 [MIT License](LICENSE) 发布，可自由使用、修改与再分发，请保留版权与许可声明。
