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


## 听书（v1.6.0，分支 feat/tts）
- **MiMo-V2.5 TTS 流式朗读**：`TtsPlayer.java` 直连 `https://api.xiaomimimo.com/v1/chat/completions`（模型 `mimo-v2.5-tts`，音色 `冰糖`，PCM16 24kHz 单声道），用 `AudioTrack` 流式播放，第一块音频约 0.6s 到达；长文本自动按句切成 ≤110 字的段顺序请求。
- **交互（v2.10.0）**：工具栏只有一行 **目录 上章 下章 设置 听书 书架**。「听书」按钮两态：未播放时显示「听书」→ 点击从本页播放；播放/暂停中显示「**停止**」→ 点击直接停止并清掉通知；**暂停/继续只放在通知栏**。
- **后台播放**：`TtsService.java`（前台 Service + 通知栏「暂停/继续/停止」），退出阅读页、回桌面、锁屏都继续朗读；`onResume` 回来会同步状态并跳到正在读的位置。
- **后台稳定性（v2.10.0）**：
  - 听书期间拿 `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_HIGH_PERF` WifiLock（`WAKE_LOCK` 权限），锁屏不让 CPU/Wi-Fi 休眠；停止/出错/销毁时释放。
  - 首次听书在 Android 13+ 自动申请 `POST_NOTIFICATIONS`，避免前台服务通知（含暂停/停止按钮）被系统隐藏。
  - 服务改 `START_STICKY`：进程被系统回收后会重启，按 `Prefs` 里记的「听书路径 + 字符偏移」重新读文件、跳到下一句开头续播；点通知直接打开同一本书。
  - 整章并发预取改为「2 个并发上限的常驻预取池」（之前只在播放当前段时临时补一个，后面仍可能断粮），每个 HTTP 请求登记并在停止时 `disconnect()`；单个单元请求失败自动重试 1 次；读到一半断流若已拿到音频当作本段结束，不当作失败。
- **自动续播**：读完当前页自动翻到下一页（或下一章）从页首继续，直到全书读完或手动停止；**播放中锁定翻页**（点击/滑动/音量键翻页会提示「听书中，请先停止播放再翻页」，暂停时允许浏览）。
- **按章整段提交（v2.0.0）**：一次把整章剩余文本交给 TtsService，服务按句切成 ≤100 字段落顺序请求，不会在跨页处把一句话切两段；界面只按进度（字符偏移）自动翻页（`onProgress` → `syncPageToGlobalOffset`）。
- **并发预取**：同时开 2 个 fetch 线程（保持 2 段预取），保证"读完当前句之前下一句请求已发出"，播放不卡顿。
- **内嵌分类模型**：`VoiceClassifier.java` 用 ONNX Runtime（onnxruntime-android 1.20.0）加载 `assets/tts/model_int8.onnx`（MiniRBT-H256 多任务 int8 量化，11.1MB）+ `vocab.txt`，按相同输入模板（【“……”】整段 + 目标引文）分类。新模型输出 `logits_qc(3) / logits_voice(3) / logits_gender(3) / logits_age(5)`：qc 判对话/非对话/不确定（阈值 0.50），音色头判 冰糖/茉莉/苏打（女声统一用冰糖，茉莉已雪藏，阈值 0.70），音色低置信时用性别头 female(阈值 0.60) 兜底；320 条评测集最终音色准确率 88.4%（旧模型 72.5%）。
- **按类别选音色（全部预置音色，无 voicedesign）**：**旁白固定「白桦」（男声）；对话按内嵌分类模型结果映射：女性→冰糖、男性/未知/低置信度→苏打**；非角色与短引号不拆，合回旁白。
- **对话不再带 user 指令（v2.10.1）**：统一走 `mimo-v2.5-tts` 预置音色，裸文本提交（请求里只有 assistant 文本 + audio.voice），不再用 voicedesign，也不再拼【角色】【场景】【指导】或 `(风格)` 标签；v2.10.0 的导演指令实测更做作，已去掉。
- **听书（MiMo TTS）**：`设置 → 听书` 填写 MiMo API Key；`mimo-v2.5-tts` 预置音色（白桦/冰糖/苏打）。
- **章节标题独立生成 TTS + 段落间隔（v2.10.2）**：
  - `TtsService` 先按行处理：**章节标题行（`ChapterSplitter.isHeading`）单独成为一个朗读单元**，不和前后正文合并（不再把标题和正文拼在一次请求里）；同一行内再按引号拆旁白/对话、超长按句末切。
  - 单元之间插入静音：**标题后 450ms、换段落后 320ms、章末 300ms**（PCM 静音帧写入 AudioTrack，暂停时也会停住）。
  - 修复「读完一章自动停止」：`onProgress` 报章末偏移（== 下一章 start）时 `syncPageToGlobalOffset` 会提前把 `curChapter` 推到下一章，随后 `onAllDone` 再 `curChapter+1` 就跳过一章、且可能被误判成最后一章；现在用 `ttsChapter` 记录提交 TTS 的章号，`onAllDone` 按 `ttsChapter+1` 续播，进度也被钳制在提交章范围内。
- **按引号拆朗读单元（v2.3.0）**：先按句末标点/长度切 span，再把每个 span 按 `“…”` 拆成单元——引号**内**（不含引号符号）→ 对话单元，走分类模型 + voicedesign 音色；引号**外**（叙述、说话人提示）→ 旁白单元，固定「冰糖」。分类模型仍用**整段含引号外上下文**（与 `predict.py` 训练模板一致）；同时把引号外的段落文字作为「场景」塞进 voicedesign 的 user 指令里。
- **并发预取 3 段**：`PREFETCH = 3`，播放到第 i 段时补发第 i+3 段，播放不卡。
- **翻页进度按播放头真实比例**（v2.5.2）：`reportUnitProgress()` 用 `getPlaybackHeadPosition()` 相对单元起始帧算比例，单元读完再补一次末尾偏移（之前的 ArrayDeque 边界法只在单元末报一次，翻页太晚）。
- **切分修正**（v2.5.2）：先在整章文本上按 `“…”` 拆旁白/对话单元，再对超长单元按句末切分——避免跨 span 的引号被漏掉、整段当旁白。
- **音色区隔**：青年男性→苏打、青年女性→**茉莉**（不是冰糖，避免和旁白撞）、老年男性→白桦（均为预置音色，彼此差异明显）；老年女性/幼儿/非角色/未知→voicedesign（未知改成"45 岁粗犷中年男"，故意与旁白女声拉开）。
- **跨章续播**：本章 `onAllDone` 后自动 `openChapter(+1)` 继续，直到全书读完；只有用户点「停止」或 `onError` 才中断。
- **BGM 与听书同进同退但不复位**：`BgmPlayer` 静态单例只做 `start/pause`，**绝不 stop/release**；暂停 TTS、停止 TTS 都只 `pause()` 保留播放位置，下次听书 `start()` 从断点继续，不从头开始。
- **短引号不拆分（v2.7.0）**：引号内少于 3 个字（拟声词、单字应答）不拆成对话单元，整段按旁白「冰糖」一路念下去。
- **非角色合回旁白（v2.7.0）**：模型判成 `non_dialogue`（拟声、内心独白、招牌、群声）的引号**不换音色**，与相邻旁白合并成同一个朗读单元，由旁白从头念到尾。
- **预分类放后台线程**：`prepareAndPlay()` 在 `tts-prepare` 线程里做切分 + ONNX 分类 + 合并，不阻塞主线程。

- **按段落开头读**：`trimToSentenceStart()` 若页首是上一页句子的残句，会跳到第一个句末标点后开始，不从半句读起。
- **背景音乐**：`BgmPlayer.java` 循环播放内置纯音乐 `res/raw/bgm_loop.mp3` —— 《天空之城》配乐（用户从爱给网下载，MP3 22.05kHz 立体声 64kbps 160 秒 1.2MB，个人自用；商用需自行确认授权），音量 0.16 铺底；设置里可开关「听书时播放背景音乐」。播放/暂停/停止与朗读联动；退出阅读页（onPause）一并停止。替换：把新文件放 `res/raw/bgm_loop.{m4a,mp3,wav}` 并保持 `R.raw.bgm_loop` 引用即可。
- **API Key 由用户自己填写**：设置面板新增输入框 + 「保存 API Key」，存 `SharedPreferences`（`Prefs.ttsKey()`）；未填写时点「从本页播放」会提示并跳设置面板。**App 内不内置任何 Key**。
- 需 `INTERNET` 权限（已加）；APK 因内置bgm增至约 1.5MB。

## 版本记录
- v1.0.0 初版：书架扫描/进度/极简墨水屏 UI/目录切分/字体导入
- v1.1.0 修复翻页“重复一行”（按 行高×每页行数 精确裁剪）；新增 EPUB；上下边距；字体体系
- v1.2.0 字重、边距拆分、手动扫描、返回键拦截、系统字体中文名解析
- v1.3.0 字体选择器预览、字重 0–100 拖拽条、四向边距（下边距可为负）
- v1.4.0 去掉内置汉仪字体，APK 回到 ~90KB，仅保留系统字体 + 导入字体
- v1.6.0（feat/tts 分支）听书：MiMo TTS 流式朗读当前页 + 内置纯音乐背景 + 用户自填 API Key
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
- 零宽空格只影响 Android 的换行点，渲染不占宽度，`map[]` 对应的字符位置保持不变（听书/进度偏移不受影响）。

## v2.11.0：Qwen3-0.6B 联合模型（音色 + 表演 7 头，外置）

- `QwenJointClassifier.java`：单个 Qwen3-0.6B ONNX（int8，约 600MB）同时输出
  `logits_qc(3) / logits_voice(3) / logits_gender(3) / logits_age(5)` +
  `logits_emotion(7) / logits_intensity(3) / logits_pace(3)`；
  输入两套模板（音色 `【“引文”】 整段 + " 目标引文：引文"`、表演 `[类型]/[前文]/[当前]/[后文]`），
  分词用 `QwenTokenizer`（assets/tts/qwen/vocab.json + merges.txt，Qwen3 BPE）。
- 模型外置：`/sdcard/Android/data/dev.zht.einkreader/files/qwen/qwen_joint_int8.onnx`
  （`adb push` 即可；也支持 app 内部 `files/qwen/`）。缺失时自动回退 MiniRBT `model_int8.onnx`。
- `TtsService.prepareAndPlay` 改为**整章先切分再批量分类**（批大小 4，一次 forward 出 7 头），
  然后按 `styleTag`（如 `(愤怒 语速偏快)`）拼在 TTS 正文前 + 按 qc/voice/gender 阈值选音色（与桌面端一致）。
- `Prefs.qwenVoice()` 开关（默认开）；关掉或模型缺失即回退旧的 MiniRBT 流程。
- 自检：`QwenSelftest.run(ctx)`（在设备上验证分词 + 7 头输出）。
