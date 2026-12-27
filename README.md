# 墨水阅读（EinkReader）

纯 Java + 系统原生 View 的墨水屏 TXT / EPUB 阅读器，零第三方依赖，APK 约 130KB。

## 功能
- **本地书架**：手动点「扫描」递归扫描 /sdcard（跳过隐藏目录、DCIM/Music 等，MediaStore 补充），支持 `.txt` 与 `.epub`；「管理」可移除书籍（移除后不再自动加入）。默认按自定义分组显示：书架首页每个分组折叠成一行组头 + 最多 2 本书，其余显示「… 还有 N 本，点此查看全部」，点组头「进入」或该行展开整组；未分组的书归入「（未分组）」置底；「管理」模式临时展开全部分组；「排序」只负责最近阅读 / 标题（中文拼音序）/ 大小 / 文件时间；「管理」里每本书可点「分组」从已有分组中选择或新建分组，也能移除书籍。分组名随进度写入 progress.json 同步。
- **阅读进度**：按全书字符偏移保存（翻页/暂停/退出即存），书架显示已读百分比，再打开回到上次那一页。
- **墨水屏设计**：纯白底 #FFFFFF + 纯黑字 #000000（可切夜间反色），禁用窗口/Activity 动画与过渡，按钮按下反色反馈无涟漪，翻页整页重绘。
- **自动切分目录**：识别「第X章/节/回/卷/集/部/篇」「卷X」「序章/楔子/引子/前言/尾声/后记/番外/完本感言」「Chapter N」；识别不到则按 4000 字分节；超长章节（>12000 字）自动续切。目录浮层可跳转。
- **EPUB 支持**：纯 Java 解析（container.xml → OPF → spine → xhtml 转纯文本；目录读 EPUB2 toc.ncx / EPUB3 nav.xhtml，无目录用 h1~h3/title 兜底）。
- **字体**：
  - 系统通用：衬线（默认）/ 无衬线 / 等宽
  - 系统字体列表：扫描 `/system/fonts` 等目录（≥400KB），TTC 自动选简体 SC 字面
  - 选择器内**每条字体直接渲染预览文字**「永字八法 中文阅读 天地玄黄 123」
  - 支持 SAF 导入本地 `.ttf/.otf/.ttc`
- **排版调节**：
  - 字号 12–48sp；行距 1.0–2.6；**字重 0–100 拖拽条**（0 常规，100 描边 5% 字号）
  - 左边距 0–64 / 右边距 0–64 / 上边距 0–80 / 下边距 -80–64（可为负，压掉底部空白）
  - 段首缩进两格（自动去原行首空白，标题行不缩进）
  - 夜间反色、阅读常亮可开关
- **书签**：工具栏「书签」一键在当前页添加书签（重复位置会提示已有）；目录浮层内「书签」页签列出全部书签（章节名 + 上下文摘要），点击跳转、长按删除，也可在书签页点「＋ 当前页」添加；书签按全书字符偏移保存，随 `progress.json` 双机同步（取并集）。
- **全文搜索**：目录浮层「搜索」页签输入关键词回车或点「搜索」，列出最多 300 条匹配（上下文摘要），点击跳转；关闭浮层自动收起键盘。
- **操作**：点击屏幕左 30% 上一页 / 右 30% 下一页 / 中间 40% 呼出工具栏；长按 = 工具栏；左右滑动翻页（左滑下一页、右滑上一页）；音量键、方向键、空格、PageUp/Down 翻页；音量键 350ms 内连按只翻一页（防误触）。
- **翻页设置**：「左右点击都到下一页」「左滑右滑都到下一页」两个独立开关（音量键不受影响）；「沉浸式全屏」默认开，隐藏状态栏/导航栏。
- **其他**：页脚显示章节名 + `页/总页 百分比`；全屏；编码自动识别（UTF-8 / UTF-16 BOM / GB18030）；>64MB 拒绝；返回键逐级关闭浮层/工具栏后回书架，书架 2 秒内按两次才退出。

## 构建
```bash
export GRADLE_USER_HOME=~/.gradle
~/.gradle/wrapper/dists/gradle-8.5-bin/*/gradle-8.5/bin/gradle --no-daemon --offline :app:assembleRelease
# 产物: app/build/outputs/apk/release/app-release.apk
```
- AGP 8.3.2 / compileSdk 34 / minSdk 28 / targetSdk 34 / Java 17
- 签名密钥 `keystore.jks`（口令 android，别名 eink，自用测试密钥，可自行替换）
- `gradle.properties` 里的 `android.aapt2FromMavenOverride` 指向本机 aarch64 原生 aapt2，换机器请按需修改/删除

## 代码结构
```
app/src/main/java/dev/zht/einkreader/
  MainActivity.java    书架：扫描/列表/进度/管理移除/设置面板/字体导入
  ReaderActivity.java  阅读：加载、排版、翻页、目录、设置、进度保存、按键
  PageView.java        自绘阅读页（纯 Canvas，无动画）
  Paginator.java       StaticLayout 排版分页 + 段首缩进 + 偏移映射
  ChapterSplitter.java 章节/目录识别与兜底分节
  TextLoader.java      编码识别与读取
  EpubLoader.java      EPUB 解析（纯 Java，org.w3c.dom + ZipFile）
  BookScanner.java     存储遍历 + MediaStore 扫描 .txt/.epub
  ShelfStore.java      书架与进度持久化（SharedPreferences JSON）
  SettingsPanel.java   设置面板 + 字体选择器（带预览）
  Fonts.java           字体管理（系统通用/系统字体/已导入）
  FontMeta.java        TTF/OTF/TTC name 表解析（选 SC 字面）
  Slider.java          自绘黑白拖拽条
  Prefs.java / Book.java / Ui.java / AppEnv.java
```

## 使用
1. 安装 APK（包名 `dev.zht.einkreader`，应用名“墨水阅读”）
2. 点右上角「扫描」→ 首次会请求存储权限，允许后扫描本机 TXT / EPUB
3. 书架点书进入阅读；中间点一下呼出底部工具栏（目录 / 上一章 / 下一章 / 设置 / 书架）

## 版本记录
- v1.0.0 初版：书架扫描/进度/极简墨水屏 UI/目录切分/字体导入
- v1.1.0 修复翻页“重复一行”（按 行高×每页行数 精确裁剪）；新增 EPUB；上下边距；字体体系
- v1.2.0 字重、边距拆分、手动扫描、返回键拦截、系统字体中文名解析
- v1.3.0 字体选择器预览、字重 0–100 拖拽条、四向边距（下边距可为负）
- v1.4.0 去掉内置汉仪字体，APK 回到 ~90KB，仅保留系统字体 + 导入字体
- v1.5.0 左右滑动翻页、左右点击/左右滑动都到下一页开关、音量键防误触、边距步进 1、默认下边距收紧、沉浸式全屏
- v1.5.1 目录识别增强：放宽标题标点限制（句尾 ？/！/” 与标题内逗号不再误杀）、
  支持「第X张」错别字（仅当章号与前后连续时采纳）、支持「第X话」「正文 第X章」、
  【第X章】/（第X章）括号形式、Chapter1 无空格；带逗号且章号突然倒退的行判为正文；
  修复中文数字解析（零/〇 映射错位）。
- v1.5.2 修复 Android 11+（含红米 Android 15）扫描无权限：增加 MANAGE_EXTERNAL_STORAGE
  声明，点「扫描」时引导到系统“所有文件访问权限”页面，返回后自动扫描；
  Android 10 及以下仍走 READ_EXTERNAL_STORAGE 动态权限。
- v1.6.0 双机同步：新增 SyncStore.java，书架+阅读进度可导出到
  `/sdcard/Download/墨水阅读/progress.json`，启动/返回书架/阅读退出时自动导出与合并
  （同一本书取 lastRead 较新的一方；路径不同时按 标题+大小 匹配）；
  设置面板新增「导出进度 / 导入合并」按钮。书籍文件本身靠文件夹同步（Syncthing 等）或手动拷贝。

## v1.6.0（2026-12-25）
- 双机同步：
  - 同步文件：`/sdcard/Download/墨水阅读/progress.json`（书架+进度），启动/回书架/退出阅读时自动导出与合并（同一本书取 lastRead 较新一方；路径不同时按 标题+大小 匹配）；设置面板提供「导出进度 / 导入合并」。
  - 局域网同步（同一 Wi-Fi，无需电脑/服务器）：设置里 A 机点「开启共享」（临时 HTTP 45872 + UDP 广播发现 45871），B 机点「发现设备并同步…」选择设备 → 双向合并进度并互传缺失 TXT/EPUB（`POST /sync`、`GET/POST /book`、`GET/POST /progress`、`GET /ping`）。新增权限 INTERNET/ACCESS_NETWORK_STATE/ACCESS_WIFI_STATE/CHANGE_WIFI_MULTICAST_STATE，manifest 开启 usesCleartextTraffic。
- 红米 Android 15 扫描权限修复已包含（v1.5.2：MANAGE_EXTERNAL_STORAGE + 引导到“所有文件访问权限”页面）。
- v1.6.1 修复局域网同步失败：服务端 /sync 响应里误写 `new JSONArray(progressJsonArray())`
  （JSONArray 不是 Collection，抛 JSONException 导致连接被直接关闭、客户端报“连接失败”）；
  改为直接放入 JSONArray。另为 LanSync 增加 `Log` 日志（tag=LanSync：启动/发现/HTTP 错误/异常堆栈），
  发现列表过滤本机 IP，POST/GET 非 200 时把 HTTP 状态与响应写进日志并作为错误信息返回。
- v1.6.2 书架排序与分组：工具栏新增「排序」浮层，排序支持最近阅读 / 标题 / 大小 / 文件时间，
  分组支持不分组 / 按文件夹 / 按阅读状态；标题与分组名使用 Collator 中文排序，设置在 Prefs 持久化；
  分组标题显示组内书籍数量，返回键可关闭浮层。
- v1.6.3 自定义分组：书支持用户自定义分组名（Book.group 存入 ShelfStore 与 progress.json 同步）。
  弹输入框填分组名（留空取消分组）；未分组的书归入「（未分组）」置底。
- v1.6.4 书架 UI/逻辑调整：
  - 书架默认按分组显示，分组头带「进入」按钮；进入分组只显示该组书籍（可点「返回分组」或按返回键退出）；
  - 「排序」浮层只负责排序（最近阅读/标题/大小/文件时间），设置项 `shelfGroup` 移除；
  - 给书分组改为弹出已有分组列表选择，末尾提供「取消分组」「＋ 新建分组…」；
  - 「管理」模式下每行显示「分组 / 移除」；分组视图里每行显示「换分组」；
  - 没有书的分组自动隐藏。
- v1.6.5 分组折叠：书架首页每组最多露出 2 本书，组头显示「分组名 · N本」+「进入」按钮，
  超出部分显示「… 还有 N 本，点此查看全部」点击展开该组；管理模式下展开全部分组以便批量改分组/移除；
  空分组自动隐藏。
- v1.7.0 书签 + 全文搜索：
  - 书签：阅读页工具栏新增「书签」按钮一键书签；目录浮层改为「目录 / 书签 / 搜索」三页签；
    书签列表显示「序号. 章节名 + 上下文摘要」，点击跳转、长按删除、书签页可点「＋ 当前页」添加；
    书签按全书字符偏移保存在 Book.bookmarks，写入 ShelfStore 与 progress.json（同步时取并集）；
  - 搜索：搜索页签输入关键词回车或点「搜索」，在当前书全文匹配（忽略大小写，最多 300 条），
    结果带「章节名 + 前后文摘要」，点击跳转；打开搜索页自动弹键盘，关闭浮层或按返回键收起键盘；
  - 工具栏按钮文案「上一章/下一章」精简为「上章/下章」以容纳 6 个按钮。
- v1.7.1 搜索结果每条增加所属章节名（与上下文摘要分行显示），搜索后列表回到顶部。
- v1.7.2 分组同步：Book.groupAt 记录分组修改时间；progress.json 增加 groupAt 字段；
  同步合并时两端都有 groupAt 按修改时间较新者胜出（支持清空分组），
  对旧版对端（无 groupAt）仍按「远端非空且本地未分组或阅读更新」兼容合并。

## 阅读配色 + 全面屏（v2.9.0）
- **阅读背景色四档**（设置面板「阅读背景色」循环切换）：白色 / 米黄(#F2E9D8 墨黑 #3A342B) / 护眼绿(#CCE8CF 深绿 #1E3B23) / 夜间(#111 浅灰 #B9B9B9)。统一由 `Theme.java` 提供 `bg()/ink()`，`Ui.WHITE/Ui.BLACK` 与控制栏、浮层、列表、拖拽条同步换色；旧 `invert` 开关兼容（迁移为「夜间」档）。
- **全面屏适配**：Android 11+ 用 `WindowInsetsController.hide(statusBars|navigationBars)` + `setDecorFitsSystemWindows(false)`，低版本走旧 `SYSTEM_UI_FLAG_IMMERSIVE_STICKY`；主题里加 `windowLayoutInDisplayCutoutMode=shortEdges` 让内容延伸进刘海/挖孔区；书架页也全屏。

## 排版：放宽标点禁则（v2.9.1）
- `Paginator.build` 在组装显示串时，于**行首禁则类标点**（`、。，．！？：；）】」』》〉”’…％‰,.;:!?)]}"'`）前插入零宽空格 U+200B → 允许它们出现在下一行行首，上一行因此可以排满，不再被“标点不能打头”硬挤短。
- 同时在**行尾禁则类标点**（`（【「『《〈“‘([{`）后插入 U+200B → 允许开括号/引号留在行尾。
- 零宽空格只影响 Android 的换行点，渲染不占宽度，`map[]` 对应的字符位置保持不变（进度偏移不受影响）。
