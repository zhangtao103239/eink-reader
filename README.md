# 墨水阅读（EinkReader）

纯 Java + 系统原生 View 的墨水屏 TXT / EPUB 阅读器，零第三方依赖，APK 约 90KB。

## 功能
- **本地书架**：手动点「扫描」递归扫描 /sdcard（跳过隐藏目录、DCIM/Music 等，MediaStore 补充），支持 `.txt` 与 `.epub`；「管理」可移除书籍（移除后不再自动加入）。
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
- **交互（v2.6.0）**：工具栏只有一行 **目录 上章 下章 设置 听书 书架**。「听书」按钮三态：初始「听书」→ 点击从本页播放；播放中变「暂停」→ 点击暂停；暂停时变「继续」→ 点击继续。**停止只能从通知栏的「停止」按钮操作**（第二行听书面板已删）。
- **后台播放**：`TtsService.java`（前台 Service + 通知栏「暂停/继续/停止」），退出阅读页、回桌面、锁屏都继续朗读；`onResume` 回来会同步状态并跳到正在读的位置。
- **自动续播**：读完当前页自动翻到下一页（或下一章）从页首继续，直到全书读完或手动停止；**播放中锁定翻页**（点击/滑动/音量键翻页会提示「听书中，请先停止播放再翻页」，暂停时允许浏览）。
- **按章整段提交（v2.0.0）**：一次把整章剩余文本交给 TtsService，服务按句切成 ≤100 字段落顺序请求，不会在跨页处把一句话切两段；界面只按进度（字符偏移）自动翻页（`onProgress` → `syncPageToGlobalOffset`）。
- **并发预取**：同时开 2 个 fetch 线程（保持 2 段预取），保证"读完当前句之前下一句请求已发出"，播放不卡顿。
- **内嵌分类模型**：`VoiceClassifier.java` 用 ONNX Runtime（onnxruntime-android 1.20.0）加载 `assets/tts/model_int8.onnx`（MiniRBT-H256 多任务 int8 量化，10.7MB）+ `vocab.txt`，按 `predict.py` 相同输入模板（【“……”】整段 + 目标引文）分类；**实测 torch 与 onnx 输出最大偏差 2.4e-7，int8 与 fp32 概率差 ≤0.014**。
- **按类别选音色**：**旁白（不含引号的句子）固定用内置预置音色「冰糖」，全局统一不切换**；含引号对话句用分类模型判类别后，全部走 `mimo-v2.5-tts-voicedesign` 用文字定义音色（青年男/女、老年男/女、幼儿男/女、非角色、未知各一段描述，幼儿额外加 `(稚嫩)` `(稚嫩 正太音)` 风格标签，非角色加 `(活泼)`）。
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
