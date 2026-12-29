# Gome PC 需求清单（用户立规：逐项记下来，做完逐项核对）

> 2026-10-07 用户立规：以后我说的需求都用文本单独记下来，然后把每一项需求都做出来，
> 做完后拿文本核对需求有没有做完，如果需求有冲突就来找我核对。
> 用户说过的需求直接做，不许再问"要不要做"。

## 需求列表

### UI 1:1 复制（2026-10-07 用户：PC UI 1:1 复刻安卓端）
- [x] 播放器页面 UI
- [x] 主页 UI
- [x] 详情页 UI
- [x] 搜索页 UI
- [x] 收藏页 UI
- [x] 设置页 UI
- [x] 资源库页 UI
- [x] 添加服务器弹窗 UI（按参考图，确认按钮"连接"蓝色）
- [x] 玩家菜单和剧集面板 UI

### 逻辑功能 1:1 复制（2026-10-07 03:18:29 用户："还有所有的逻辑功能全部在复制过去"）
- [x] 详情页5个按钮逻辑：已看/收藏/合集(版本)/音频(音轨)/评论(字幕)
- [x] 资源库应用锁：设置/验证/关闭 PIN
- [x] 资源库更多菜单：删除服务器
- [x] 服务器编辑：长按服务器卡片编辑
- [x] 搜索页服务器选择：聚合搜索药丸切换服务器
- [x] 媒体库详情跳转：主页媒体库卡片点击进详情页
- [x] 添加服务器连接：真实认证（非只保存配置）

### 短剧（2026-10-07 11:57:32 用户："短剧删掉，PC端不做"）
- [x] ~~短剧卡片/播放/管理~~ —— PC端不做，已删除

### README（2026-10-07 12:19 用户："下面的简介内容可以删掉吗"）
- [x] 删除 README.md 简介内容

### 播放器 Bug 修复（2026-10-07 用户反馈）
- [x] 剧集面板关不掉（2026-10-07 12:49 用户："弹窗卡片不消失，按钮功能点击无效"）
  - 加点外部关闭（对齐安卓 dim 点击）
  - 加 ESC 关闭（PC 适配）
  - 注意：不加 X 按钮（安卓没有，用户指出"自己乱加"）
- [ ] 进度条只有一半、按钮显示不全（2026-10-07 12:54 用户："进度条怎么只有一半，按钮显示不全"）
  - 根因：选集面板盖住右半边工具栏
  - 待验证：面板可关闭后是否正常
- [x] 左边按钮改全屏+音量（2026-10-07 13:13 用户："把左边的三个按钮删掉，改成全屏按钮和音量调节"）
  - 删除投屏/画面比例/旋转/锁定/倍速
  - 左边只留：全屏按钮 + 音量条
- [x] 下集和弹幕图标显示不全（2026-10-07 13:38 用户："下集按钮和弹幕按钮的图标都没显示全"）
  - 根因：VectorIcon的arc解析bug（1.0.59重画图标去arc）
- [x] 1G缓存没生效（2026-10-07 13:49 用户："怎么只缓存了这么一点，1G的缓存是不是没有生效"）
  - 根因：Prefs有缓存设置，但MpvPlayer.init()里没设置mpv的cache参数
  - 修复：init()加cacheEnabled/cacheSizeGb参数，设置cache=yes + demuxer-max-bytes=1G/2G/3G（对齐安卓）
- [x] 音量条改进度条样式（2026-10-07 13:52 用户："音量条改成进度条那种样式"）
  - 新建VolumeBar类：6dp轨道+14dp白圆，拖动调音量（同SeekBar样式）
- [x] 全屏模式工具栏无法呼出（2026-10-07 13:56 用户："点击全屏进入全屏模式后工具栏无法呼出"）
  - 改用AWT真全屏（GraphicsDevice.fullScreenWindow），标题栏去掉后鼠标事件正常
- [ ] 全屏模式顶部白条没去掉（2026-10-07 13:56 用户："顶部的白条还在，把它去掉"）
  - 1.0.61用undecorated导致闪退，已回滚（1.0.62）
  - 1.0.63改用JNA+Win32 SetWindowLongPtr修改窗口样式，不重建HWND（按Gemini分析建议）
  - 进入全屏：保存原style/bounds → 去WS_CAPTION/WS_THICKFRAME → 设为显示器完整bounds（覆盖任务栏）
  - 退出全屏：恢复原style/bounds
- [ ] 1.0.61工具栏不自动隐藏（2026-10-07 15:40 用户："忘说了1.0.61工具栏不自动隐藏"）
  - 根因：MPV鼠标哨兵Lua脚本高频触发mouse_move，工具栏刚隐藏278ms就被唤醒
  - 修复：删除哨兵脚本，AWT Canvas已有mouseMoved/mouseDragged/mouseClicked监听
- [x] 上下集和选集切换无效（2026-10-07 13:59 用户："点击上下集和选集卡片里面切换剧集无效"）
  - 根因：player用remember缓存，换集时还是旧player
  - 修复：remember(episodeId)，换集时销毁旧player建新player
- [x] 进度条满宽没做到（2026-10-07 14:08 用户："进度条满宽没做到"）
  - 根因：bottomBar用BoxLayout不撑满
  - 修复：改BorderLayout，progressRow放NORTH（1.0.57）
- [x] 按钮加半透明背板（2026-10-07 14:08 用户："全屏按钮圈内点击也没做到...给按钮加一个半透明背板"）
  - PlButton画几乎透明黑圆，整个32×32可点（1.0.57）
- [x] 全屏按钮加圈+整个圈可点击（2026-10-07 13:40 用户："给全屏按钮加上其它按钮同款的圈，然后整个圈内都是点击区域"）
  - 加圈：ic_pl_fullscreen.xml 加圆圈路径
  - 整个圈可点击：PlButton 加 contains override，整个32×32响应（用户13:44："它只能点击圈内的线条有效，改成整个圈内都有效"）

### Dock（用户：先复制安卓全部参数，再等比例放大适配PC）
- [ ] 核对安卓 Dock 真实实现（HostActivity/布局/drawable），再定 PC 参数
- [ ] M玻璃固定参数不得缩放：真模糊 radius 24f、#55FFFFFF、顶部高光、#AAFFFFFF 描边

### 发包流程（2026-10-07 用户立规）
- [ ] 发包前检查代码 10 遍
- [ ] 有问题修好后直接发，不用问用户
- [ ] 不要急着交作业

### 播放器顶栏（2026-10-07 16:35 用户："把电池图标删掉"）
- [x] 删除顶栏右上角电池图标（PC 无电池，画满格无意义）
  - AwtToolbarPanel：rightPanel 去掉 BatteryIcon，类一并删除

### 资源库页（2026-10-07 16:41 用户三条）
- [x] 删掉资源页右上角两个图标（锁 / 更多）
- [x] 点服务器卡片进主页，点服务器头像进编辑
  - ServerCard 加 onAvatarClick，头像 Box 单独 clickable
  - 2026-10-07 17:05 用户：点击服务器无效，不能进入主页
  - 根因：头像的 clickable 跟卡片的 combinedClickable 冲突
  - 修：头像改用 pointerInput + detectTapGestures
  - 2026-10-07 17:28 用户 1.0.70 仍无效
  - 根因：onServerSelected 只 reloadKey++，没跳 Screen.Home
  - 修：GridScreen 加 onServerSelected 参数，Main.kt 传 { screen = Screen.Home }
- [x] Dock 修好：太黑，拿安卓 M玻璃 参数
  - 根因：Robot 抓屏模糊抓到黑色，dock 发黑
  - 修：停用抓屏，直接按安卓参数画（#55FFFFFF 底 + #99FFFFFF→#00FFFFFF 高光 + #AAFFFFFF 描边）
  - 2026-10-07 17:03 用户：dock 太透，"又是你自己调的吗"
  - 根因：我多加了一层 Color.White(alpha=0.85f) 的底
  - 修：删掉自加的白底，只用 M玻璃 三件套
  - 2026-10-07 17:28 用户 1.0.70 仍不满意
  - 根因：M玻璃#55FFFFFF 是配 BlurView 真模糊的，PC 无真模糊时纯色太透
  - 修：Dock 用 DockTintNoBlur(#BFFFFFFF) 模拟毛玻璃糊感，高光描边不变
  - 2026-10-07 17:46 用户：第三方 dock 主题在 Win11 亚克力出来前就做出来了，PC 自己写真模糊
  - 修：DockBlurState 改用 Window.paint() 抓窗口内容（不用 Robot 抓屏），
    MGlassBox 补上 blurredBackdrop 绘制，Dock 换回标准 #55FFFFFF 底，
    Main.kt 加 500ms 定时更新模糊背景
  - 2026-10-07 18:01 用户 1.0.72"没有任何改变"，"高斯模糊去哪里了"
  - 根因：window.paint() 抓不到 Compose Skia 渲染的内容，模糊没生效
  - 修：改回 Robot，用 window.locationOnScreen 换算正确屏幕坐标，
    加全黑检测（抓失败时不更新）

### 编辑服务器弹窗（2026-10-07 16:58 用户："删除和图标功能啦？"）
- [x] 加删除按钮（编辑模式左下角红色）
- [x] 更换图标：搬安卓 ServerIconHelper（图标库下载+自动匹配+缓存+选择器）
  - Prefs 加 get/setCustomIconUrl
  - ServerIconHelper.kt（桌面版）：OkHttp+Skia，~/.gome/server_icons 缓存
  - IconPickerDialog：搜索+网格选择+清除自定义
  - AddServerDialog：编辑模式顶部图标预览+更换图标
  - ServerCard：头像显示自定义/自动匹配图标

### 主页只加载一次（2026-10-07 用户："主页的信息只有第一次启动的时候后台刷新，其它时候不要刷新"）
- [x] HomeDataCache 单例：libs/libItems/resume/latest 只在第一次启动时后台加载一次
- [x] HomeScreen 改用缓存，切回主页不再触发刷新
- [x] 出错时可手动重试

### 资源库砍掉多余刷新（2026-10-07 用户："把资源库的刷新砍了"）
- [x] GridScreen 删除 LaunchedEffect（拉媒体库列表+每库4张图，但页面显示的是服务器卡片，数据从没用上）
- [x] GridScreen 简化为直接显示 ServerCardsGrid（本地数据，无网络请求）
- [x] 用户确认：资源库页只需要点击服务器跳转到主页

### 轮播图顶到窗口最上沿（2026-10-07 用户："顶部还留一段空白区域干嘛"）
- [x] LazyColumn 去掉顶部和水平 contentPadding，轮播图全宽置顶
- [x] 继续观看/媒体库/各库分区各自加 20dp 水平内边距

### 主页缓存按服务器隔离（2026-10-07 用户："是你播放器的问题"——主页卡加载）
- [x] HomeDataCache 记录 serverKey（协议+host+端口+路径+用户名），服务器变了自动清空重载
- [x] retry() 同步 serverKey，避免 loading 卡死

### 图片加载换 HttpURLConnection（2026-10-07 用户："下面的信息都加载不出来"——海报灰框）
- [x] EmbyImageLoader 改用 HttpURLConnection（OkHttp 在部分服务器 unexpected end of stream，数据接口早已换，图片漏了）

### 第一批真 bug / 假功能修复（2026-12-27，审计清单）
- [x] 锁屏锁死解不开：播放器加独立锁屏按钮，锁定后仅该按钮保留可点，进度条/音量条同步禁用
- [x] 自动选字幕覆盖手动选择：工具栏与详情页字幕选择统一走 `MpvPlayer.setSubtitleTrack`，后台自动选字幕最终写入前复查手动标志并与手动选轨互斥
- [x] 切服/登录清掉已填的备用线路：`Prefs.rememberCurrentServer` 刷新当前服务器条目时保留原 `backup*` 字段
- [x] 投屏假搜索：删除“正在搜索设备/重新搜索”假流程，按安卓明说“当前版本不支持投屏”
- [x] 搜索入口核实无误不做：James 纠正审计结论，搜索入口在收藏页右卡；代码核实入口存在且可达，本批不改搜索入口

### 渐变主题第一批止血（2026-12-27，James 批准三批方案）
- [x] B1 登录页白字浅底：登录页恒浅底，标题/副标题/演示入口固定深字，进入时重置渐变文字状态
- [x] B2 主页加载/错误态白字浅底：加载/错误态重置为深字，错误框固定深字
- [x] B3 设置浮层污染底下主页/详情文字色：compact 设置浮层不再写全局渐变文字状态
- [x] B6 轮播背景色状态残留：按服务器与轮播候选批次 key 化；无轮播或候选全不过时显式落浅灰+深字
- [x] B8 取色失败永久缓存/缓存无上限：色相、背景色失败只保留 30 秒 TTL；色相/背景色/轮播判定/图片负缓存均加 LRU 上限

### 渐变主题第二批底板模型对齐安卓（2026-12-27，James 批准）
- [x] D1 移植 PosterDark 取色：整图色相族采样、跳黑白、平均色向灰 128 对半混
- [x] 底板整屏纯色层 + alpha 滚动变透，行程 1200dp，删底部 10% 渐变段（D2/U1）
- [x] D3 文字硬切：删全局 gradientTextT，主页/详情按有效底色页面局部下发字色，次级字掺底色 38%
- [x] D6 波浪淡化移植 WaveFade：主页/详情内容块背景 + 负边距重叠大图底，淡化与内容底色同层
- [x] B4 淡出进度由 LazyColumn 真实滚动偏移算，返回主页不丢状态
- [x] D7 轮播换色对齐安卓：滑动途中保持旧色，停稳瞬时换色
- [x] D4/D5 James 决定保持 PC 现状不做：hero/详情高度维持 640dp 不按主题变，分区顺序维持继续观看→媒体库→各库不按主题切

### 渐变主题第三批清理（2026-12-27，James 批准）
- [x] 去掉“现代”第三档：设置单选只剩原版/渐变；旧存档 modern 迁移到原版（现代本是原版布局加红色点缀且半残，迁原版不丢浅色习惯）
- [x] H3 删色相取色死代码与旧渐变色辅助函数
- [x] H4 预取按主题门控+限量：原版不取底板色，轮播只预下一页，首页卡片预取限 96 张，与 192MB 图片缓存对齐
- [x] U3 注释对齐：Prefs 主题、缓存上限、预取、弹窗/玻璃固定色
- [x] H2 删 dock 残骸与设置 dock 假设置；顶栏+浮层形态原样保留

### 1.0.549 主页卡死与轮播下空灰修复（2026-12-27，James 实机日志/截图）
- [x] 空灰回归：negativeTopMargin 只缩报告高度未上移，内容块在轮播下多出 220dp 空档；改真上移，轮播与继续观看恢复相邻（1.0.545 高度关系），详情同修
- [x] 卡死诱因：大图底部淡化去每页全图 Offscreen 离屏层，改有效底色按 WaveFade 模板叠色，像素结果不变
- [x] WaveFade mask 改固定 720x220 模板全进程共享两张，换色只换 tint；不再按窗口全宽逐像素建图、改尺寸每帧重建重传

### 1.0.550 详情页选集缩略图顶部被压修复（2026-12-27，James 实机截图）
- [x] 详情头图按宽x9/16 测量、报告高 640dp，宽屏溢出部分 zIndex 在内容块之上压住选集缩略图顶（覆盖层是 hero item 图片及其底部叠色，不是内容块背景淡化层，后者在最下面）；头图裁到 640dp，hero 底部叠色窗口底边对齐 640dp 淡满接内容块纯色。James 纠正首页无遮挡，主页未动。

### 1.0.551 首页滚动卡顿闪烁修复（2026-12-27，James 实机日志）
- [x] 卡顿根因：第二批把全部内容分区合并成一个巨型 LazyColumn item，9 行全部常驻组合/绘制、懒加载回收失效，滚动约 7fps（日志帧间隔均约 140ms、图片零加载）。分区拆回独立 item，首分区保留 WaveFade 负边距挂法，其余分区纯色背景绘制层读色
- [x] alpha 累计偏移改按 item 高度表累计（进程级缓存，返回主页不跳变）；1200dp 行程、640dp 高度、分区顺序不变
- [x] 闪烁：字色硬切加 118..138 迟滞带，阈值附近来回滚动不翻字色；轮播自动翻页在纵向滚动中暂停
- [x] 首页渐变核实：alpha/effectiveBg 代码路径真变；底板层与内容块同为 blend(dark,alpha) 不吃变化；滚 600dp 底色通道变 38~77、滚 1200dp 全到页面灰。不明显主因是 PosterDark 取色近灰（通道差<30）只有明度变化 + 7fps 卡顿掩盖；行程参数未改

### 1.0.552 首页画面冻结与看门狗漏报修复（2026-12-27，James 实机纠正：未进详情、卡在首页）
- [x] 触发源定位：NAV detailIdFor/Detail PerfDiag 不是后台预取——openDetail 只有条目点击回调可达；滚动拖动松手落在轮播/卡片触发 clickable，内部 screen 已切 Detail 并组合（自动选集、相册下载日志），但渲染冻结在首页最后一帧，James 看到的是首页卡死。加滚动误触防护：纵向滚动中/停滚 250ms 内、轮播横向翻页中不导航，并记录点击来源
- [x] 看门狗漏报根因：非首页心跳只靠协程 delay，渲染/GPU 停滞时 delay 照常跳；帧采样只在首页且每 5 秒连续请求 2 秒帧（vsync 失效时 2 秒 2127 帧，诊断本身打满渲染）。改全页面帧心跳（250ms 请求一帧）+ 主线程心跳双盯，任一停滞超 3 秒同步落盘堆栈（不经日志队列），窗口隐藏不误报
- [x] 冻结诱因降载：图片解码缓存 192MB→128MB（两次冻结日志缓存均钉在 190-191MB 上限）、首页预取 96→64 张、详情相册 12 张剧照延后 2 秒串行加载，不与切页首帧叠加打满 GPU 提交
- [x] 首页持续卡顿闪烁（James 体感为准）：新日志滚动窗口 p95 144-164ms、卡片图每窗加载 70-92 张且服务器不理 maxWidth 返回 3000x5333/4320x7680 原图，单张解码 64-132MB 挤爆缓存反复淘汰重解；解码后按请求宽等比缩放再缓存。alpha 改滚动增量累计，消除高度估算校正瞬间底色跳档闪烁；字色翻转/alpha 跳变加 GradientDiag 诊断日志
- [x] 海报/图片一直闪（James 精确症状）：EmbyImage 以 fallbackUrls 列表对象为 remember/LaunchedEffect key，调用方重组现拼列表导致图片状态反复重置、加载链重跑，缓存淘汰时闪回占位；改按候选 URL 内容拼稳定键。卡片原图缩放后单张约 1MB，128MB 缓存可容纳百余张不再滚动淘汰重解；预取降至 48 张与缓存对齐，不与可见卡片抢缓存

### 1.0.553 统一毛玻璃（2026-12-27，James 指令“统一毛玻璃”）
- [x] 参数对齐安卓 M 玻璃（DialogHelper.frostedBg/applyDockFrosted）：真模糊 radius 24（安卓实为 24，20 是顶栏胶囊圆角）+ #55FFFFFF 底 + 顶部高光 #99FFFFFF→#00FFFFFF + #AAFFFFFF 描边。浮层卡原 tint #B3FFFFFF 过实、Haze tint effect 整体染色，改模糊层上叠 #55 白三层同构
- [x] 顶栏服务器胶囊/收藏/窗口控制按钮由实底 #BFBFBF 改 Haze 真毛玻璃（圆角 20 对齐安卓 serverPillBlur/btnHomeFavBlur）；Haze 源由弹窗开才捕获改为常挂，模糊面积限胶囊/卡片区域。滚动帧间隔需实机复验，回退则收窄捕获
- [x] 播放器面板统一抓帧模糊+M 玻璃层：弹幕设置等 PlayerGlassCard/选集 EpisodePanel 原已有 Robot 抓帧降采样模糊，tint 165/205 过实降至 110/140、高光对齐 #99；FrostedPopup 原 #D9 实底补抓帧模糊+白纱+高光+描边。视频在 mpv 独立层，Haze 源不含视频帧，抓帧为打开瞬间静态帧、不随视频实时更新（与安卓 mGlassStatic 同类），不假装实时真模糊
- [x] GlassDialog 调用点均在 Main 叠卡宿主 provider 内（图标选择/确认/简介等已真毛玻璃）；无宿主回退仅剩播放器页等 provider 外调用，播放器面板已走抓帧模糊。系统文件选择器不动

### 1.0.554 播放器面板模糊跟随视频 + 玻璃面次级字加深（2026-12-27，James 实机反馈）
- [x] James 指出弹幕设置面板模糊定死只取第一次。根因：Robot 抓帧只能在打开前抓，面板盖住区域后抓到的是面板自己。改 LiveGlass：面板打开期间每 400ms 从 mpv screenshot-raw 取视频帧（先 window 坐标与 Canvas 一致，不支持切 video letterbox 映射），按面板屏幕坐标裁区域、降采样 1/4 重模糊，模糊底跟随视频。取帧+模糊单后台线程 fixedDelay 不叠加；暂停且进度没变跳过、seek 后重抓；黑帧/失败保留上一帧不闪回；关闭立即停。PlayerGlassCard/EpisodePanel/FrostedPopup 三面板共用，PlayerScreen 注册 player+Canvas
- [x] 玻璃面次级字普遍太淡（James 设置卡截图：左侧导航未选中项/说明文字/分组标题/版本号发虚）：DialogSubText #555555→#333338 中央一处覆盖浮层卡全部次级字（33 处引用），玻璃面 chevron 跟随加深；播放器面板 subColor #8E8E93→#4A4A52（深玻璃 #999→#C9C9D1），FrostedPopup 前缀/禁用字同步加深
- [x] 播放器模糊强度与主页 Haze 观感对齐（James 两图对比：主页设置卡海报糊到不可辨，播放器弹幕面板人影轮廓清楚、更透）：采样 1/4→1/8、盒式模糊半径 8 三遍→12 四遍，白纱 PlayerGlassCard/FrostedPopup 110→165、EpisodePanel 140→175（深玻璃同步加实）。以观感对齐为准，不以等效参数为准

### 1.0.555 播放中主页透出修复（2026-12-27，James 实机截图纠正为正在播放）
- [x] 播放中主页轮播/继续观看整层透在播放器上（播放器标题/网速/进度条/控制按钮都在、mpv 在播）。根因：1.0.553 hazeSource 常挂整屏离屏捕获，切播放页时捕获层销毁与 SwingPanel heavyweight Canvas 创建同帧叠加，Compose 渲染停在主页帧；AWT 工具栏独立窗口照常更新。改：点播进播放器前先摘 Haze 源、等 150ms 再切页；回主界面恢复源，顶栏胶囊/浮层卡真毛玻璃不变
- [x] 实时模糊（James 指出抓帧不是实时模糊、播放器以前与主页共用窗口）：查清层级——视频是 mpv 原生 HWND 表面（wid 子窗口或 render API swapchain 画在 Canvas 上），不在 Compose 场景里，主窗口 Haze 模糊源只含 Compose 内容、模糊不到视频；Compose overlay 又被 heavyweight Canvas 压住，故面板走独立 JDialog。改 DWM acrylic（SetWindowCompositionAttribute ACCENT_ENABLE_ACRYLICBLURBEHIND）：系统合成器实时模糊面板背后的视频，零抓帧、随视频实时变；PlayerGlassCard/EpisodePanel/FrostedPopup 三面板接入，acrylic 成功跳过抓帧与白纱自绘（只留高光/描边），失败/非 Windows 回退 LiveGlass 抓帧

### 1.0.556 播放器面板置顶不消失修复（2026-12-27，James 实机截图）
- [x] 切到其他应用后弹幕设置面板仍浮在最上层盖住其他窗口。根因：PlayerGlassCard/EpisodePanel 设 isAlwaysOnTop=true，且 JDialog(owner as? Frame) 在 owner 是工具栏 JWindow 时铸空，面板成无主全局置顶窗口。改：三面板（PlayerGlassCard/EpisodePanel/FrostedPopup）owner 挂最顶层主窗口、去掉 alwaysOnTop；新增 PanelWindowGuard 监听主窗口/面板失焦与最小化，焦点去其他应用时面板隐藏（菜单弹窗直接关）、回主窗口恢复，焦点在本应用窗口间转移不误藏。退出播放器统一关闭三面板（此前未关）。工具栏窗口已有失焦隐藏定时器，不动
- [x] 字幕选择面板下沿压住进度条、底部圆角没裁住呈方角（James 第二张图）：acrylic 是系统整矩形模糊，paint 的圆角 shape 裁不住。三面板统一设窗口 shape 圆角裁剪；锚点面板下沿上移避开控制栏（锚点上方进度行+边距共 52），选集面板下边距 80→100
- [x] 呼出卡片时控制栏影响点击与滚动（James 补充）：工具栏 JWindow alwaysOnTop 盖住面板，重叠区点击/滚轮被控制栏拦截。工具栏去 alwaysOnTop（owned 窗口 z 序随主窗口，显示时 toFront 保在视频之上），面板打开 toFront，面板区域内点击/滚轮归面板

### 1.0.557 面板方角与位置未生效修复（2026-12-27，James 实机：2个问题都没解决）
- [x] 弹幕菜单面板四角仍方角、下沿伸进底部黑边。根因：AWT Window.shape 裁不住 DWM acrylic 整矩形合成；位置只按锚点上移 52，工具栏隐藏/坐标滞后时仍越界。改 WinAcrylic.roundCorners：DWM 窗口圆角偏好 + SetWindowRgn 圆角区域，显示后调用，三面板统一；面板下沿硬钳制到主窗口底边上方 104（控制栏区外）
- [x] 鼠标在卡片上是箭头时无法点击和滚动，只有变手才行（James 实机）。根因：透明窗口按像素 alpha 命中测试，acrylic 是合成器视觉层不参与命中；面板高光渐变下半 alpha=0、无填充区域点击/滚轮穿透到下层窗口，光标呈下层箭头。改：三面板 paint 全形填 alpha=1，视觉无变化、命中全覆盖

### 1.0.558 面板方角真修复（2026-12-27，James 日志实锤）
- [x] WinAcrylic roundCorners 失败：CreateRoundRectRgn 挂错 DLL（在 gdi32 不在 user32），JNA 抛错且抛错点在 DWM 圆角代码之前，DWM 那条根本没执行，双保险一条没生效。改 gdi32 绑定、rgn/dwm 独立 try、SetWindowRgn 用 DPI 物理像素、滑入动画后复apply，日志记 rgn/dwm/scale/bounds
- 面板位置 James 确认已在控制栏上面、没问题，不改下沿位置

### 1.0.559 面板四角白月牙修复（2026-12-27，James 实机截图）
- [x] 面板四角圆了但角上白色月牙。根因：内容 shape 内缩 1 逻辑像素、半径 16（FrostedPopup 8），窗口裁剪区域贴窗口外沿，环带内只有 acrylic 白纱无内容，角部最宽呈月牙；DWM 系统圆角半径约 8 与内容 16 两套裁剪叠加。改：裁剪区域内缩 1 与内容 shape 严格对齐（物理像素乘 DPI），DWM 圆角偏好关掉（DONOTROUND）只靠 SetWindowRgn 一套，三面板 dlg.shape 同步内缩。面板位置不动

### 1.0.560 首页卡死修复（2026-12-27，James 日志 gome-debug-fa4180d8）
- [x] 首页 23:35:17 卡死超 3130ms：渲染帧停滞、主线程心跳正常，堆栈唯一 RUNNABLE 渲染线程 skiko-dispatcher-to-block-on 卡在 Skia Direct3D flushAndSubmit 原生层，AWT/协程全空闲、图片零加载。根因诱因：1.0.553 起 Haze 整屏离屏捕获源常挂（顶栏胶囊常驻真模糊），每帧整屏捕获+模糊提交 GPU。改：恢复 1.0.553 前策略，Haze 源只在弹窗开时捕获（关后保留 400ms 等滑出动画），源不活跃时不下发 LocalHazeState 免胶囊空跑 hazeBlur；顶栏胶囊平时保留 M 玻璃 tint/高光/描边，弹窗开时真模糊；进播放器先抑制源等 150ms 再切页不变
- [x] 字幕面板四角仍有白色残留、底部两角明显（James 1.0.559 新截图）：裁剪与内容严格对齐时内容抗锯齿半透明边缘压 acrylic 白纱露白。改裁剪半径比内容半径大 2px，角部弧线内移吃掉环带，直边不动，三面板统一
- [x] 面板后仍露一层方底（James 1.0.559 日志+截图）：roundCorners rgn=true dwm=true bounds 265x720 phys 530x1440 区域尺寸无误，但 acrylic 合成器背景层不被 SetWindowRgn 裁住，1.0.559 关 DWM 系统圆角（DONOTROUND）后方底全露。改 DWMWCP_ROUND 让 DWM 按圆角裁背景层，SetWindowRgn 半径+2 继续收角

### 1.0.561 面板四角残留换路线（2026-12-27，James 实机 1.0.560 字幕面板底部两角仍白）
- [x] acrylic 合成器裁剪路线三版失败（1.0.558 gdi32 绑定、1.0.559 内缩对齐、1.0.560 半径+2+DWM 圆角）：合成器白纱层与内容圆角之间永远有环带。换路线弃 acrylic 删 WinAcrylic，三面板模糊回 LiveGlass 抓帧自绘（250ms 取帧），paint clip 严格裁圆角。取舍：250ms 步进跟随换四角干净
- [x] 追加：主页顶栏模糊恢复常驻真模糊（James 1.0.560 反馈模糊没了）：TitleBackdrop 顶条 80dp 1/2 降采样捕获 + 胶囊 BlurEffect，不整屏捕获防卡死；弹窗卡 Haze 策略不变

### 1.0.562 面板实时模糊恢复 + 右侧胶囊模糊错位修复（2026-12-28，James 否决取舍）
- [x] James 否决 1.0.561 的 250ms 抓帧步进：面板模糊必须实时，四角同时干净。换路线：恢复合成器实时模糊但不用 acrylic accent policy 整矩形白纱层（SetWindowRgn 裁不住、DWM 系统圆角固定约 8px，与内容半径 16 之间永远有白色月牙环带）；改 DwmEnableBlurBehindWindow + 圆角区域（hRgnBlur 按内容半径裁剪），合成器实时模糊面板背后视频、模糊区域严格等于内容圆角；内容 shape 内缩 1 改贴窗口边全覆盖不留环带，白纱改本地 paint 全覆盖绘制（BlurBehind 只模糊无白纱）。三面板统一，失败回退 LiveGlass 抓帧。日志记 WinAcrylic blurBehind ok=
- [x] 主页顶栏右侧窗口控制胶囊模糊错位、左侧正常（James 实机截图）。根因：1.0.561 顶条 backdrop 1/2 降采样录制、胶囊 scale(2) 放大绘制，Skia 模糊滤镜在 scale 变换下边界偏移随胶囊 x 增大漂移，右侧模糊失效呈锐利。离屏复现（彩色条纹+左中右三胶囊采样像素）验证：scale=0.5 时左对齐模糊、中过渡右移、右完全锐利；条带改 1:1 录制（约整屏 1/9 像素，仍不整屏捕获、卡死红线不变）后三胶囊过渡都居中对齐

### 1.0.563 面板实时模糊换 accent 纯模糊路线（2026-12-28，James 要求不变：实时+四角干净）
- [x] 1.0.562 的 DwmEnableBlurBehindWindow 路线作废：微软官方文档明说 "Beginning with Windows 8, calling this function doesn't result in the blur effect"，返回 S_OK 但 Win8+ 无模糊，日志 ok=true 是假阳性。删该路径，注释写清弃用原因防走回头路
- [x] WinAcrylic.apply 改 SetWindowCompositionAttribute + ACCENT_ENABLE_BLURBEHIND（accentState=3 纯模糊、无系统白纱层），不用旧 ACRYLICBLURBEHIND=4（整矩形白纱与内容圆角之间白色月牙环带，1.0.558~560 三版治不好）；accentFlags=0（系统边框位全关）、gradientColor=0（系统不叠色层），白纱继续三面板 paint 本地全覆盖贴边绘制（PlayerGlassCard/EpisodePanel/FrostedPopup 已核对）
- [x] 圆角裁剪保留现有 roundCorners（SetWindowRgn 圆角区域 + DWM 圆角偏好 ROUND + 360ms 后复apply），半径与内容 shape 一致不改；内容圆角半径、PC 布局不动，250ms 步进不回退；失败仍回退 LiveGlass 抓帧
- [x] 日志区分新路线：WinAcrylic accentBlurBehind ok=（含 state/flags/color）；顶栏胶囊 1:1 条带、首页 Haze 弹窗才捕获等 1.0.562 其他改动一处不动

### 1.0.564 面板四角深色月牙与底边描边不均修复（2026-12-28，James 1.0.563 放大截图）
- [x] 弹幕菜单面板四角都有深色月牙残留（底部压黑边最明显、顶部高光下较淡）、底边白线描边不均。根因：系统 accent 纯模糊层由 DWM 按其小圆角（约 8）裁剪，三面板 paint 白纱/高光按内容圆角（PlayerGlassCard/EpisodePanel 半径 16、FrostedPopup 半径 8）clip 填充，两弧之间环带只有模糊无白纱，透出背后深色视频呈月牙；描边以内容边界为中心线绘制，外半被窗口区域裁掉，底边只剩内半且抗锯齿不均
- [x] 改：三面板 paint 白纱/高光/alpha=1 命中填充改整矩形填充盖住环带，圆角外形只由窗口 shape/SetWindowRgn/DWM 裁剪决定，四角一致；描边内缩半线宽全落窗内、弧与外形同心。内容圆角半径、面板位置、实时 accent 纯模糊不变
- [x] 追加首页卡死（James 1.0.563 日志 17:15:29 卡死超 3416ms，渲染帧停滞、主线程心跳正常，堆栈 skiko-dispatcher-to-block-on 卡 Skia Direct3D flushAndSubmit，页面 Home、图片零加载、缓存 104 张/127MB）：顶条 backdrop 每帧重录整内容一遍 + 双胶囊 BlurEffect 24 是 GPU 提交量大头。改顶条重录限频约 30fps（跳过帧胶囊用上一录制帧），顶栏模糊不关、跟随不丢

### 1.0.565 面板四角深色残留修复（2026-12-28，James 1.0.564 实机截图）
- [x] 面板模糊在（深色场景误判实心，已纠正），白纱量不动。问题只四角深色残留：DWMWCP_ROUND 时 DWM 按小圆角（约 8）裁 accent 模糊层，与窗口区域半径 16 两弧间环带只有白纱无模糊，压深色视频呈深色残留
- [x] 改：DWM 圆角偏好改 DONOTROUND 关系统小圆角裁剪，外形只由 SetWindowRgn 内容半径决定；DWMWA_BORDER_COLOR 设 COLOR_NONE 关系统边框深边。白纱量、内容圆角半径、面板位置、实时 accent 纯模糊不变，三面板统一
- [x] James 拍板：面板圆角统一半径 8 与系统模糊层弧度对齐（PlayerGlassCard/EpisodePanel 16→8，FrostedPopup 本为 8），DWM 圆角偏好恢复 ROUND，两弧重合无环带。白纱量与实时模糊不动
- [x] James 定：换回系统 acrylic 实时模糊（state=4）继续调圆角，面板圆角统一 8；白纱量对齐主页观感 alpha 85 量级（系统 tint 0x55，本地 paint 白纱 acrylic 时不叠）
- [x] 首页又卡死（James 日志 17:39:17 超 3297ms，渲染线程 flushFrame，轮播每 5s 加载 2560 大图纹理上传叠顶条 30fps 重录整内容）：顶条重录限频 32→66ms，轮播大图 maxWidth 2560→1920 降纹理上传量。顶栏模糊不关

### 1.0.566 面板圆角披锋修复（2026-12-28，James 1.0.565 实机截图）
- [x] 圆角边缘披锋（毛刺/锯齿）。根因：AWT shape + SetWindowRgn 都是 GDI 硬边二值区域无抗锯齿，与 DWM 圆角抗锯齿边三层叠加，硬边切弧出毛刺。改：DWM 圆角成功时只留 DWM 单层裁剪，清 shape 与区域；DWM 不可用才回退硬边区域。三面板描边加 VALUE_STROKE_PURE。半径 8、实时 acrylic、面板位置不变
- [x] 点开卡片时控制栏自动隐藏（James 问）：自动隐藏 3 秒计时未查面板，鼠标在面板上不刷新计时。改面板打开期间暂停隐藏、控制栏保持显示，关面板后恢复计时

### 1.0.567 点开卡片控制栏仍被隐藏（2026-12-28，James 1.0.566 实机确认）
- [x] James 定：删控制栏自动隐藏代码，不要暂停逻辑。出处：3 秒计时隐藏与 ToolbarWindowManager 失焦隐藏均在 1.0.543 原源码已有，1.0.566 加的面板暂停判断（PlayerScreen + 三面板 isOpen）一并删。控制栏常显
- [x] 控制栏双层叠加：旧 Compose 顶/底控制条（进度条/弹幕开/全屏/日志）透出在 AwtToolbarPanel 下，删旧层，只留 AWT 一层

### 1.0.568 播放连续性整批（2026-12-28 James 批准整批，复查安卓 2.0.81 后实现）
核查结论（逐项核安卓源码）与默认取舍：外挂字幕只详情入口；片尾不做服务器 credits 章节（安卓没有）；标记按钮保留 PC 悬浮形态，只改语义+电影门控。
- [x] 共用前置：PlayerScreen mediaSourceId 改 var currentMediaSourceId by remember(episodeId)，取址/reportPlaying 改读它，reportProgress/reportStopped 补传源；applyTrackSelection 扩统一 applyTracksOnFileLoaded（详情指定>每剧记忆>默认中文）；工具栏单例新回调切集更新（updateContinuityCallbacks，仿 updateEpisodeCallbacks）；MpvPlayer.TrackInfo 扩 codec/channels/default/forced/external/ffIndex，工具栏删自有 getTracks 改 player.listTracks()，保留原始 title 不替换
- [x] 1 切版本：复制 ic_detail_version.xml 到 PC drawable，工具栏右组首位版本钮；showVersionDialog 现取 PlaybackInfo 列 MediaSource（Name+WxH，当前勾），点新源双写 Prefs picked_source_<episodeId>/picked_source_name_<seriesKey>，内存变量同步（安卓切集不跟随是 bug 不照抄），同 mpv 实例 play 新址 seek 回原位置恢复暂停、重应用音轨字幕记忆、reportPlaying 新源；取址严格模式源不命中报错不 Static 冒充；详情弹窗 tid 改选中集、双写、读回画勾失效清；起播顺序 详情id>按剧名找源>默认；切集清旧 id 按名找源
- [x] 2 每剧记忆：Prefs audio_lang_/audio_track_/manual_sub_<seriesKey>。音频手动选双存语言+codec|声道|序号，详情选存语言命中补身份，应用顺序 详情>记忆(语言归一匹配优先default，不中 codec+声道唯一/序号兜底)>默认，语言归一表照抄安卓 PlayerActivity normalizeAudioLang。字幕只存播放器手动签名 lang||title，关闭清记忆，双空不写，顺序 详情>记忆>默认简中。详情选择改传 Emby 流 Index 按 ff-index 匹配
- [x] 3 外挂字幕：详情字幕弹窗读 IsExternal/Codec 标外挂，三字段 subtitleExternal/Index/Codec 贯通 PlaybackSelection/Screen.Player/PlayerScreen；YambyClient.downloadSubtitleBytes 1MB 上限抛错；fileLoaded 后下载 BOM 转 UTF-8 写临时文件 sub-add select 置手动标志，失败提示回落默认简中，代际校验，切集/切版本不带
- [x] 4 跳过片头片尾：YambyClient.getIntroRange 拉 Chapters 首个 intro 章节，区间内出跳过片头按钮 seek 章末不自动；手动片头 fileLoaded 后自动 seek 一次；手动片尾 remain<manualOutro+5 起 5 秒倒计时提前；最后一集退出播放器倒计时标已看退出；标记按钮前后 3 分钟出现，电影不出现，0 秒拒绝提示；门控 fileLoaded、seek 重置倒计时、切版本期间暂停判定、集列表未到不立倒计时
- [x] 追加：音量条拖动无效修复（刻度不一致：拖动回写 0-1、同步再除 100 刷回近 0；且只松手写音量。改全程 0-100、按下/拖动/松手实时写 mpv volume、拖动中同步不回写）
- [x] 1.0.569 恢复控制栏自动隐藏原功能（James 纠正：让删的是 Muse 后加代码，不是整个功能；1.0.567 误删 1.0.543 原有 3 秒计时隐藏+失焦隐藏）。恢复 PlayerScreen 3 秒无交互自动隐藏（566 前原样，无面板暂停分支）、ToolbarWindowManager 失焦隐藏；只删 Muse 后加的 1.0.566 面板暂停与三面板 isOpen（已删不恢复）。面板打开时控制栏行为回原源码状态。双层旧控制栏删除、播放连续性保留。
- [x] 1.0.569 追加：片尾标记按钮不出现修复（James 1.0.568 截图剩余 1:11 无按钮）。显示条件本身对（!isMovie && 剩余<180），根因是按钮为 Compose 轻量覆盖层，被 heavyweight 视频 Canvas 压住。跳过片头/设片头/设片尾/下一集倒计时/提示五件改 AWT JWindow 悬浮 Canvas 上方，位置文案点击逻辑同原版。
- [x] 1.0.569 追加：切集 Canvas 未就绪修复（James 1.0.568 切第15集初始化失败，日志 Canvas 已创建 0x0）。根因：videoUrl 兜底只等 500ms 就报 initError，报错后 VideoCanvasArea 移除、Canvas 永不再创建；新 Canvas 0x0 创建后单次 invokeLater 漏通知。改兜底最长等 10s 轮询可用即初始化，Canvas 就绪通知改 250ms 周期复查至成功（15s 停）。
- [x] 1.0.570 悬浮按钮白矩形无字修复（James 1.0.569 实机截图左下设片头变白矩形）。根因：Windows LAF 的 JButton 不认 setBackground、自绘白色按钮面，白字压白底看不见。五件（跳过片头/设片头/设片尾/下一集倒计时/提示）改自绘组件 OverlayButtonComponent，同层绘制不依赖 LAF。位置样式对齐安卓 activity_player.xml：跳过/下一集右下 marginEnd24 marginBottom120，bg_dialog_rounded 半透明白 #F2FFFFFF 圆角16 深色字 #1A1A1A 14 padding20/10；标记按钮进工具栏进度条上方左右端（安卓 btnIntroMark start|top“片头”/btnOutroMark end|top“片尾”52x32 白字 bg_skip_mark #80000000 白描边2 圆角16），白矩形删。
- [x] 1.0.571 顶栏返回按钮对齐安卓（James 截图左上 X 左下橙色角标残留）。安卓 btnBack 顶栏左 marginStart16 文字“返回”52x32 bg_skip_mark 半透明黑底白描边圆角白粗字12，旁 btnPip“小窗”（PC 无画中画不做假按钮）。PC X 改同样式返回钮，橙色角随 X 删。标记按钮按安卓样式进度条上方左右端（1.0.570 已做）。
- [x] 1.0.571 追加按钮背板统一毛玻璃（James 定）：返回/片头/片尾/跳过/倒计时/提示每按钮独立 JWindow + acrylic 合成器实时模糊，本地 M 玻璃白纱 #55FFFFFF+高光 #99->#00+白描边 #AAFFFFFF 圆角16 深色字；位置文字照安卓（返回顶栏左52x32、标记进度条上方左右端52x32、跳过右下 margin24/bottom120）。返回/标记跟随控制栏显隐。
- [x] 1.0.572 片头按钮左下贴底+控制栏不出现修复（James 1.0.571 两张实机截图）。位置数值错：标记 bottomOffset=12 是距画布底 12px，不是进度条上方；改按工具栏 SeekBar 实际屏幕 bounds 定位（左 seek.x+7、右 seek.x+seek.width-7-52、y=seek.y-36，安卓 margin7/52x32）。显隐跟随工具栏窗口实际可见（失焦隐藏时 controlsVisible 标志仍 true，返回/标记悬着）。控制栏不出现：悬浮按钮/弹幕/加载 JWindow 可聚焦抢焦，主窗口失焦后工具栏失焦隐藏且 anyFocused 恒 false 唤不回；三类悬浮窗 isFocusableWindowState=false，anyFocused 认 owned 窗口焦点链；鼠标唤出改位置轮询（工具栏/弹幕/悬浮窗盖住 Canvas 时 mouseMoved 到不了 Canvas 监听）。
- [x] 1.0.573 片头标记按钮横向偏右修复（James 1.0.572 实机截图，片头压在 00:42 上方偏右）。根因：标记横向锚 SeekBar 组件左缘（seek.x+7），SeekBar 在进度行信息图标+当前时间标签之后，按钮整体偏右约一个时间标签宽；片尾锚 SeekBar 右缘同理偏左（其后还有时长标签）。改横向锚进度行整行左右端（progressRowBoundsOnScreen：片头左缘对齐信息图标左缘、片尾右缘对齐时长右缘），纵向仍贴 SeekBar 上方，52x32/毛玻璃/显隐跟随不变。
- [x] 1.0.573 追加片头按钮双层背板+无法点击修复（James 1.0.572 实机）。双层根因：acrylic 系统层由 DWM 按系统圆角约8裁剪，本地 paint 又画圆角16填充+白描边，两弧之间环带呈第二层边框。删本地圆角层：白纱/高光整矩形填充，外形只由 DWM 裁剪一层决定（同三面板 1.0.564）。无法点击根因：透明窗口按像素 alpha 命中，acrylic 层不参与命中，白纱 alpha85/高光下半 alpha0 处点击穿透；加 alpha=1 整矩形命中填充（同 1.0.557 面板命中区），contains 整矩形，mouseClicked 改 mousePressed（300ms 同步重建组件时 clicked 被吞），同步每轮 toFront 防工具栏盖住抢点击。focusable=false 本身不挡鼠标，保留防抢焦。
- [x] 1.0.574 片头按钮仍偏右+纵向落左下压音量条+右下双层影修复（James 1.0.573 实机截图）。偏右：1.0.573 锚 progressRow 容器 bounds 实机仍压时间标签，偏移正好信息图标+时间标签宽；改锚点直取组件 locationOnScreen（markAnchorBoundsOnScreen：左缘=信息图标左缘、右缘=时长标签右缘、纵向=SeekBar 行），不经容器 bounds、不兜底 SeekBar 左缘，锚点值记日志核对。纵向：锚点为空时标记按钮落回 bottomOffset 贴底左下压音量条；改锚不到就隐藏标记按钮，绝不贴底。双层影：按钮半径16 与 DWM 系统圆角约8 两弧环带+acrylic 窗口 DWM 投影右下偏移；半径统一 8 与 DWM 一层（同三面板 1.0.565），关 DWM 窗口阴影（NCRENDERING_POLICY disabled）。
- [x] 1.0.574 追加片头按钮先在底部然后才上来修复（James 实机）。初始定位在底部、同步后才移：锚点未就绪时落贴底定位+池复用窗口带旧位置先露帧。锚不到隐藏标记按钮（上条），重建时先隐藏窗口、换内容定 bounds 后再显示，首次显示即进度条上方正确位置。
- [x] 1.0.575 切集后返回/片头按钮不见修复（James 1.0.574 实机截图，第5集控制栏在、返回/片头不见）。根因：pendingCanvas 按 episodeId 键控，切集换新状态对象；悬浮按钮同步协程 LaunchedEffect(Unit) 捕获旧集变量，切集后读到的永远是已移除旧 Canvas（isShowing=false），整组按钮被隐藏且不恢复。改 AtomicReference 每帧组合写入最新 Canvas、协程读引用跟随新画布；隐藏时清签名，新 Canvas 就绪整组重建显示。
- [x] 1.0.575 追加切集 Canvas 未就绪复发修复（James 1.0.574 实机第16集初始化失败）。根因同类捕获过期：VideoCanvasArea 的 hasNotified 按 episodeId 键控、onCanvasReadyOnce 按集重建，但 SwingPanel factory 只跑一次，闭包捕获首集状态/回调，切集通知发给旧集、新集 pendingCanvas 恒 null。改 AtomicBoolean 不键控+rememberUpdatedState 最新回调，切集重置并对已就绪 Canvas 立即补通知。1.0.569 只修 0x0 漏通知。
- [x] 1.0.576 加载中黑屏+片头悬左下修复（James 1.0.575 实机截图+日志 gome-debug-32c5d824.log）。日志已起播（fileLoaded、续播 961 秒、GPU present），画面被加载窗盖住：加载窗只靠 LaunchedEffect(fileLoaded) 边沿关闭，fileLoaded 先 true/加载窗后创建或重复回调覆盖引用时旧窗无人关闭整屏黑。改加载窗单例（建新先关旧）、已 fileLoaded 不显示、定时器自查 fileLoadedRef 自关。片头悬左下：悬浮按钮同步状态在 invokeLater 排队前捕获，加载阶段 EDT 忙排队期间控制栏已隐藏/锚点已 null（日志锚点 null 与正常交替，anchor x=212 seek x=266），旧捕获仍按旧位置显示返回/片头；改 EDT 执行时现读状态，位置跟随分支隐藏多余窗口，同步异常记日志并隐藏整组不残留。
- [x] 1.0.577 切集捕获过期同族残留三处修复（2026-12-29 早间自查审计，James 批准直接出包）。1) D 键开关弹幕 DisposableEffect(Unit) 只注册一次捕获首集 toggleDanmaku，切集后按 D 重开按首集剧名/集号重拉串集；改按 episodeId/episodeIndex/itemName 键控重注册。2) 悬浮按钮签名不带集号，Canvas 切集不换对象且文案位置不变时组件不重建，点击动作仍是上一集闭包（返回进度写进上一集、片头提示写进上一集状态）；签名加 episodeIdRef 现读值。3) 控制栏自动隐藏 LaunchedEffect(Unit) 捕获首集 dragging，切集后拖进度条判定不认拖动中；改 draggingRef 现读。
- [x] 1.0.578 首页卡死四项（James 定轮播原图 1920 不降，复查安卓对照后做）。1) 顶条只录条带：titleLayer 录制层尺寸只顶部 80dp 条带+clipRect 裁条带，限频 66ms，胶囊 BlurEffect 24 不变。2) 弹窗只录卡片覆盖区：删 Haze 整屏源，改 RegionBackdrop 只录左 460dp×卡高区域（origin 48dp 起），卡片表面绘制区域层 BlurEffect 24 按卡位对齐，#55 白纱高光描边不变。3) 缓存按屏定额（显示器物理像素*4*5 屏钳 64~128MB，2400x1800 约 86MB）+淘汰显式 close（显示引用计数在屏不关，待关队列延迟 5 秒防 load 未上屏被关，取色 retain，解码中间图/surface 关）+预取 48→18 在屏量。4) 空闲停 250ms 强制帧：真实帧 drawWithContent 打点 frameBeat，expectFrames 只在弹窗/滚动/轮播翻页/播放页预期帧，看门狗空闲无帧不误报。顶栏模糊不关、布局高度顺序圆角不动、模糊不降级。
- [x] 1.0.579 卡片模糊统一 30（James 定）。主页弹窗卡片 FrostedCard BlurEffect 24→30、顶栏胶囊 TitleBar BlurEffect 24→30、MGlass BlurRadius 24dp→30dp；播放器面板/悬浮按钮系统 acrylic 无数值不动。白纱 #55/高光/描边不变，布局圆角不动。
- [x] 1.0.579 追加详情海报糊修复（James 实机截图问没用原图）。详情头图请求 Thumb/Backdrop/Primary 2560 原图不降；根因哈希去重无宽度门控：服务器不理 maxWidth 时同图各档字节相同，先按判定 800/取色 320 解码缩放进缓存，2560 大档哈希命中拿小图顶替上屏像素化。改 getByHashSized：命中宽须 >= min(请求宽,原图宽) 否则按请求宽重解码；哈希别名升级指向更宽位图。1.0.578 缓存定额/close 未改请求尺寸与缓存键，非其引入。
- [x] 1.0.580 竖版轮播+详情兜底（James 定，效果图确认后复查再做）。轮播候选全部判定完零横图时竖版 Primary 上轮播（有横图保持只上横图），背景直接 PosterDark 有效底色不用模糊图，竖图高度与横板一致 640 居中，左右淡化渐变（对应横板底部 WaveFade 向下淡化，sideFadeOverlay 96dp）；取色/预取改 Primary。详情页 Thumb/Backdrop 判定无横图时同版式，Primary 2560 原图不降。UiMediaItem 加 primaryLargeUrl（Primary 1280，卡片 400 不够高）。布局高度顺序圆角不动。
- [x] 1.0.581 竖版改模糊铺满+左右淡化取消（James 定，效果图确认后复查再做，取代 1.0.580 渐变底+左右淡化）。轮播零横图兜底与详情只有竖版同版式：同一张竖图放大模糊铺满背景压暗（小图 Primary 400 静态 BlurEffect 48，不整屏重录防加重卡死），清晰竖图同高 640 居中硬边、左右淡化取消（sideFadeOverlay 删除），底部 WaveFade/左下暗角保留。有横图不变，清晰图原图不降（轮播 Primary 1280、详情 Primary 2560）。
- [x] 1.0.582 竖版轮播逻辑修复（James 实机截图：右侧紫色透出、底部黑条接缝、内容块颜色不一致）。逻辑三处不通：1) 轮播实测高宽x9/16、报告高 640 却无裁剪（详情头图有 clipToBounds、轮播漏了），竖版模糊背景+暗角溢出到内容块成黑条；2) 模糊背景 graphicsLayer 放大 1.15 不裁页界，beyondViewport 下一页背景越界透进当前页右侧；3) 底部 WaveFade 贴实测底边（bottomAt 未传），640 处未淡满与内容块同色不一致。改：pager 加 clipToBounds 裁到 640、每页 clipToBounds 裁页界、竖版/横版底部淡化 bottomAt=640 在报告高淡满。版式/高度/原图不动。
- [x] 1.0.583 恢复轮播原显示高（James 纠正 1.0.582 乱改高度：窗口一样海报变矮）。1.0.582 pager clipToBounds 裁到报告高 640 把实测高宽x9/16（默认窗 675）溢出显示砍掉、横版淡化 bottomAt=640 淡满，标题列底边 664 简介行在裁剪线下。改：pager 不裁恢复溢出显示与标题原位，横版淡化 bottomAt 不传贴实测底边；只裁图层防紫条黑条——每页 clipToBounds 裁页界（宽x实测高）防下一页模糊背景越界透出，竖版 VerticalPosterHero 模糊/暗角/清晰图层裁到 640（窄窗口取实际高）不溢内容块成黑条，640 以下露内容块同色。详情竖版同图层裁剪（外层原裁剪不变）。
