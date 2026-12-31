package com.watchpcremote

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内「查看更新日志」的数据源(8.0.0 ~ 8.6.0)。
 *
 * 策略(用户要求)：【联网优先，本地兜底】
 *  - 打开日志页时先并发请求网上的 changelog.json(分享页 + GitHub 双源，谁先成功用谁)；
 *  - 读得到(且能覆盖「当前版本往前的更新」)→ 直接用网上数据，从当前版本截取显示；
 *  - 读不到 / 数据不全 / 解析失败 → 回退到 APK 内置的 ALL 兜底。
 *
     * 内置 ALL 只作为兜底，以后发新版仍要往 ALL 追加一条，保证离线也能看。
     *
     * 9.4.0：用户要求把内置窗口从 10 份提到 20 份，让大家离线也能翻到更完整的历史。
     * 说明：ALL_LOGS 全量本来就已打包进 APK（takeLast 只是运行时截取，并不增减包体），
     * 所以提到 20 份不会让 APK 变大；目前共 14 个版本，20 份即显示全部历史。
     */
object ChangeLogData {
    private const val TAG = "ChangeLogData"

    data class VersionLog(
        val versionName: String,
        val versionCode: Int,
        val build: Int,
        val items: List<String>
    )

    /** 网上机器可读的日志源(与下载站 history.html 的数据一致)；双源并行 */
    const val CHANGELOG_URL =
        "https://a70e677790c38e025.app.workbuddy.host/changelog.json?sharecode=BWX4XINJGZ"
    const val CHANGELOG_URL_BACKUP =
        "https://raw.githubusercontent.com/chxmm/watch-pc-remote/master/download-site/changelog.json"

    /**
     * 测试版专用：强制日志起始版本，模拟「旧版本视角」验证从 8.1 起的历史日志。
     * -1 = 不覆盖(正式版用真实安装版本)；打测试版时临时设为 8001。
     */
    const val TEST_START_CODE: Int = -1

    /**
     * App 内置/展示日志最多保留的份数（滚动窗口，用户要求）：9.4.0 起由 10 提到 20，
     * 让大家离线也能看更完整的历史更新。完整历史仍可在联网的 changelog.json / history.html 里看。
     */
    const val MAX_LOCAL_LOGS = 20

    /** 完整日志源(打包进 APK 的原始列表，发新版往这里追加) */
    private val ALL_LOGS: List<VersionLog> = listOf(
        VersionLog("8.0.0", 8000, 76, listOf(
            "新增 QQ 群反馈渠道：设置首页新增「反馈」卡片，反馈邮箱挪到这里，下方全宽按钮展示 QQ 群号 253638004，遇到问题可即时交流。",
            "入群二维码支持放大查看：点 QQ 群号全屏放大，圆屏适配四角不裁，扫码更方便。",
            "按版本命名规则，7.9.0 之后进位到 8.0.0。"
        )),
        VersionLog("8.1.0", 8010, 78, listOf(
            "全新新手引导：首次打开自动进入分步引导，走一遍配对、切模式、各模式用法、遇到问题去哪看；圆屏适配，支持表冠/上下键滚动；点「开始使用」后不再自动弹，设置首页可随时重看。",
            "连不上蓝牙一键直达：引导第一步新增「去蓝牙页看底部说明」，点一下跳到蓝牙页并自动滚到底部排查说明。",
            "入群二维码重做：按三个定位点居中裁切、四周留白对称，放大时自动把亮度调到最高并保持常亮，关闭后恢复原设置。",
            "反馈排版更整齐：QQ 群号分两行、邮箱居中对齐，不再挤在一行被截断。",
            "键盘说明更清楚：引导里补充手表打字只支持字母和数字、暂不支持汉字。"
        )),
        VersionLog("8.2.0", 8020, 79, listOf(
            "修复「后台关不掉」，退出后不再常驻：HID 注册改为按「是否有界面在前台」管理，完全退到后台约 1.5 秒后自动注销并关闭蓝牙代理；页面切换、短暂切走、系统弹窗都不受影响。",
            "修复「清后台后下次启动特别久」：退出时主动注销干净，取消防熄屏心跳、延迟按键报告队列等后台任务；蓝牙服务异常断开后能重新获取代理，自动检查更新延后到界面显示 1.2 秒后执行，冷启动更快。",
            "连接状态与页面回调更稳妥：回首页重挂连接回调、销毁时注销，注销后才到的异步蓝牙回调不会再偷偷把注册挂回去。"
        )),
        VersionLog("8.3.0", 8030, 80, listOf(
            "新增「彻底退出并注销蓝牙」，清后台不再被拉起：设置首页新增按钮，点一下先断开已连接主机、注销 HID 注册并关闭所有界面，再清后台就不会被系统拉起；正常按返回键退出不用点。",
            "注销更快、更可靠：退出到后台的注销时机由 1.5 秒缩到 0.3 秒，并在界面隐藏/内存吃紧时立即注销；注销时先主动断开主机。",
            "注册入口收敛：各页面 onCreate 不再各自触发注册，统一收归到「是否有界面在前台」判断，被拉起但没打开界面时不会抢先挂回 SDP。"
        )),
        VersionLog("8.4.0", 8040, 81, listOf(
            "新增 4096 宽屏回中档位：「回中屏幕尺寸」新增 4096×2160(DCI 4K 影院级 4K，比 4K UHD 3840×2160 宽 256 像素)，更宽的屏幕也能准确回中，原有四档与默认 1920×1080 不变。",
            "回中动作同步适配更宽屏幕：顶到左上角的位移由 3840 提到 4320，确保 4096 宽屏也能顶到角落再回中心。"
        )),
        VersionLog("8.5.0", 8050, 82, listOf(
            "回中屏幕尺寸新增「自定义」档：5 个预设档后加「自定义(长按填)」，长按弹出宽×高输入框(默认 2560×1440，宽 640~5120、高 480~2880)，保存后回中按填写分辨率算中心。"
        )),
        VersionLog("8.6.0", 8060, 83, listOf(
            "修复「稍后再看」，下次打开还会弹引导：点了「稍后再看」下次照常弹引导，只有点「开始使用」才记住不再弹。",
            "睡眠间隔可以自己调了：Win+X→U→S 每步间隔从固定 0.6 秒改为可选「立即(无间隔)/0.3/0.4/0.5/0.6 秒」五档(默认 0.6 秒)，在「设置 → 锁屏与安全 → 高级设置」里调。",
            "表冠方向反了，引导页一键直达：使用引导「遇到问题」那节新增快捷入口，点一下跳到「翻页与表冠」设置页当场调整。",
            "设置首页「使用引导」卡片压成一行：标题后用英文括号带简短说明，圆屏更省空间。"
        )),
        VersionLog("8.7.0", 8070, 84, listOf(
            "应用内新增「查看历史更新日志」：更新弹窗和设置首页都能进，不用跳浏览器、不用手选版本，自动从当前版本开始逐版往下看(越往下越新)；联网优先读线上日志，读不到自动用内置日志兜底。",
            "日志页把「当前版本」自己的更新内容也列出来，不再只是一句「正在使用」；只差一个版本或已是最新时入口自动隐藏。",
            "设置首页「使用引导」卡片字号放大、说明填满右侧，圆屏上更清楚不裁切。"
        )),
        VersionLog("8.8.0", 8080, 85, listOf(
            "设置首页「检查更新」下方常驻显示最近 10 个版本的更新日志：不管当前是不是最新版都一直显示，不用点进去也能直接看最近几个版本更新了什么。"
        )),
        VersionLog("8.9.0", 8090, 86, listOf(
            "设置首页「最近更新日志」收成一张独立卡片：不再把最近 10 个版本铺在首页占位置，点这张「查看历史更新日志」卡片进日志页，查看最近 10 个版本的全部历史更新(最新在上、标出当前版本)。"
        )),
        VersionLog("9.0.0", 9000, 87, listOf(
            "根治手势鼠标与触摸板「一顿一顿 / 卡卡的」：借鉴开源 WearMouse 的「降低数据流到 50Hz」，传感器采样与发送节拍对齐，手势鼠标和触摸板统一按固定节拍发送，浮点残差累加到下一拍，不再逐事件抢发报告堆满蓝牙 HID 通道；慢速更连续、快速不丢位移。",
            "设置 → 手势鼠标新增「数据流频率」档位(50Hz 最稳 / 60Hz / 75Hz / 88Hz 快)，默认 50Hz，改完立即生效，同时作用于手势鼠标与触摸板；卡顿就保持或调回 50Hz。"
        )),
        VersionLog("9.1.0", 9100, 88, listOf(
            "再次修复手势鼠标与触摸板「一卡一卡」：严格对齐开源 WearMouse 官方单时基实现——手势鼠标改为传感器回调直接发送(不再叠加第二个定时器，消除双时钟「拍频」导致的忽快忽慢)，触摸板仍按固定节拍发送；两者统一四舍五入取整 + 残差累加、每帧都发报告(含 0 位移)保持电脑端报告间隔恒定、发送失败自动回补不丢位移，并收窄静止死区，慢速移动更连续。",
            "「数据流频率」档位(50Hz / 60Hz / 75Hz / 88Hz)继续保留并精确对齐 WearMouse 采样周期(50Hz=20000us、88Hz=11250us)，现在切到任意档位都更顺滑；签名与 HID 描述符不变，可直接覆盖安装、设置不丢。"
        )),
        VersionLog("9.2.0", 9200, 89, listOf(
            "快捷短语排版对齐：6 个短语按钮改为固定等高、文字居中，并按长度自动调整字号，长短语(如 IP 地址)不再换行撑高、把整行「往下坠」或挤歪上下两行，两行始终齐平不错行。",
            "快捷短语防误触：手指上下滑或表冠滚动期间(含惯性滑动)不再触发短语发送，等滚动完全停下后再等一小段静默期才响应，避免只是滑动页面就误发短语到电脑。"
        )),
        VersionLog("9.3.0", 9300, 90, listOf(
            "再次修正快捷短语对齐：改用两行独立水平排列、每行 3 个严格等高按钮，彻底解决 GridLayout 在长短语换行时把同行格子错开下坠的问题；顶边、水平中线、底边全部对齐，格子适当拉高容纳两行文字，行高固定不挤到下一行。",
            "保留「滑动停止后再触发」的防误触逻辑，快捷短语照常秒发不误触。"
        )),
        VersionLog("9.4.0", 9400, 91, listOf(
            "修正新手引导里模式切换说明的顺序笔误：实际循环是「不操控 / 触摸板 / 刷视频 / 手势鼠标」，引导里把触摸板排到了最后，现已对齐；末尾补一行英文括号提示「(触摸板可在设置中关闭)」。",
            "首页模式提示字(如「不操控」)改用醒目亮红色并略微放大，一眼就能看到当前模式。",
            "应用内界面文案中的中文全角括号统一改为英文半角括号()，更省字符、圆屏更整齐。",
            "内置/历史更新日志窗口由 10 份提到 20 份，离线也能翻到更完整的历史；日志文本本就全量打包，包体几乎不变。"
        )),
        VersionLog("9.5.0", 9500, 92, listOf(
            "设置首页新增「备份」入口(位于更新日志与反馈之间)：一键导出/导入全部设置、快捷短语、快捷键与蓝牙设备，方便清数据测更新、换手表迁移。导出支持「存到文件」(下载/腕上PC/备份/，可分享)与「导出为文本」(复制粘贴)；导入支持「从文件」与「从文本」，导入列表每个备份右侧新增红色「删除」按钮，点一下弹确认、再确认即删除。",
            "修复键盘页快捷短语对齐与高度：回到自适应矮按钮，同一行按最高一格统一等高处长，短文本紧凑、长文本整行一起拉长，顶边/水平中线/底边严格对齐、不浮动不错行；圆屏模式下输入框上下左右留白，第一行不再被圆屏裁掉，下划线随输入框一起缩短对齐(关圆屏保持原样)；滑动防误触静默期由 300ms 缩到 100ms，静止点按即点即发。"
        )),
        VersionLog("9.6.0", 9600, 95, listOf(
            "彻底修复快捷短语对齐：禁用同行按钮的基线对齐(baselineAligned=false)，并改为首帧按真实宽度同步测量、用 minHeight 锁定整行等高，长短语换行时不再把同行其它按钮拉偏、上下浮动；短短语行仍保持紧凑，开不开圆屏模式都严格齐平。",
            "修复进入键盘页偶发崩溃(ViewTreeObserver is not alive)，改为布局完成后同步测量，不再触发该异常。",
            "崩溃日志页在「清除日志」上方新增「复制日志」按钮，一键复制完整堆栈，方便反馈问题。"
        )),
        VersionLog("9.7.0", 9700, 123, listOf(
            "历经 27 个内测版(v9.6.1 ~ v9.6.27)终于把后台驻留、熄屏守护、蓝牙 HID 配对和卡第一屏这整套顽疾逐个修到底，正式版收官。",
            "手表熄屏自动锁电脑(后台守护)最终稳定：开关开 + 已连电脑时亮屏常驻轻量后台待命通知「腕上PC熄屏守护 / 已连接电脑，后台待命 · 熄屏后自动锁电脑」，在「查看后台活动」可见，不持唤醒锁、不排闹钟、不轮询；真正熄屏才启动 20 秒~5 分钟倒计时(自定义精确到秒)，执行前复查屏幕仍灭且蓝牙仍连，杜绝刚点亮就误锁。",
            "修复「熄屏 20 秒到点电脑噔一声却不锁屏」：唤醒锁不再在发键前提前释放，覆盖「按下 + 松开 + 700ms 补发」全过程，避免熄屏后 CPU 冻结让松开报告延后或丢失，Windows 收到半截按键只响提示音不执行锁屏。",
            "新增「熄屏守护测试(20秒)」(锁屏与安全 → 高级设置底部)：点按钮弹小窗提示可熄屏，从真正熄屏起固定 20 秒，完整走完且中途未亮屏才发系统通知「测试正常，熄屏守护可用」，绝不向电脑发任何锁屏键；加 2 秒轮询兜底、亮屏延迟复查与停止保护，不再一熄屏一两秒后台服务就没了。",
            "彻底根治「卡在系统图标第一屏 / 熄屏后点亮打不开」：冷启动关键路径不再做同步蓝牙/AMS binder 调用，广播与 HID 连接监听推迟 2 秒、HID 注册 1.5 秒、权限弹窗 1.8 秒；划掉后台只做最小清理，不调用 release()/closeProfileProxy，避免留下死 binder；熄屏/亮屏广播延迟 600ms 再启停服务。",
            "修复电脑配对识别不出 HID 鼠标/键盘：恢复 v9.6.0 稳定注册策略，移除会清掉 HID SDP 记录的 4 秒强制重建代理与断连主动注销；补幂等 ensureRegistered() 与配对窗口保活；蓝牙页顶部居中显示「HID已注册 / HID未注册 (请重进本界面)」(未注册标红)，本机名称移到底部，仅小米手表追加「(小米手表名称为未知设备)」。",
            "备份导入权限实测与界面精简：用隐藏探针 .watchpc_probe 闭环实测文件权限，无权限显示「没有文件权限，点击去授权」并附 AppOps / ADB 一键复制命令；删掉手表上没有文件管理器可用的绿色 SAF 目录授权入口，导入黄字去重，不再重复列目录文件。",
            "表冠方向系统级默认反转：小米 Watch 5、三星手表均反馈默认方向反了，现在页面上下翻与滑电脑滚轮在系统层面默认反过来，设置页仍显示「关」；想改回原方向打开「表冠方向反转」即可。",
            "睡眠序列每步间隔删除「立即(无间隔)」档：90ms 会让 Win+X 两级菜单来不及弹出、误命中「关机/重启」，只保留 0.3 / 0.4 / 0.5 / 0.6 秒四档(默认 0.6 秒)。",
            "细节体验：引导页蓝色「开始使用」上方新增灰色「去设置」按钮，点一次不再弹引导；「恢复默认」只恢复当前分类；两行标签冒号留在上行末尾；设置首页卡片小字同步新增功能；圆屏弹窗防截断；通知小图标改为白色鼠标剪影。",
            "签名与 HID 描述符不变，可直接覆盖安装、原有设置不丢；最低支持 Android 9(API 28)，兼容 OPPO Android 11 手表。"
        )),
        VersionLog("9.8.0", 9800, 127, listOf(
            "v9.7.0 之后又历经 3 个内测版(v9.7.1 ~ v9.7.3)反复打磨，把划掉后台残留、睡眠序列错位、熄屏守护测试三大问题全部收官，正式版发布。",
            "修复「刚启动熄屏守护测试、熄屏再点亮就直接显示测试正常」：真实守护残留的到点闹钟在测试模式下已完全屏蔽，且测试结果必须满足「确实连续熄屏满 20 秒」的硬校验，任何提前触发都退回等待重新计时；同时启动测试时清掉上次残留的结果通知，避免点亮屏幕时误看成刚测试完成。",
            "修复「划掉后台后腕控 PC 仍在后台运行、重新打开仍连着电脑」：加入「用户已划掉后台」闸门，封死退后台补拉、连接回调、冷启动补拉、熄屏广播等所有自动拉起路径，并异步断开 HID 连接与注册；重新点图标打开时闸门自动解除。",
            "修复睡眠序列在 0.4 秒档误进 Windows 搜索/重启界面：唤醒锁覆盖 Win+X→U→S 三次按下与松开全过程，按住时间 80→120ms、松开连发两帧全 0 报告，进入序列前与按 S 前各补一帧全 0 确保修饰键彻底松开；间隔档位调整为「0.5 / 0.6 / 0.8 / 1.0 秒」(默认 0.6 秒)，不再提供容易错位的 0.4 秒及以下档位。",
            "熄屏守护测试重做为单一轮询状态机：中途亮屏不再杀掉后台服务和通知，而是退回「测试已暂停，请重新熄屏」，重新连续熄屏满 20 秒即可完成；熄屏期间通知每秒刷新「剩余约 N 秒」，一眼能看到计时在走；测试模式以熄屏/亮屏广播为准，兼容 AOD 常亮手表，结果通知提到高优先级并震动弹出，全程绝不向电脑发送任何锁屏键。",
            "测试结果通知与真实守护通知严格隔离：测试期间屏蔽真实守护抢占与外部停止，只有主动关开关/恢复默认/划掉后台/彻底退出才会结束；签名与 HID 描述符不变，可直接覆盖安装、原有设置不丢。"
        )),
        VersionLog("9.9.0", 9900, 128, listOf(
            "备份文件夹改名：由「下载/腕上PC/备份」改为 APP 名字「下载/腕控PC/备份」（「控」是控制的控），导出保存位置、导入扫描黄字、备份页两处说明与权限探针路径同步更新。",
            "新备份文件名调整：由「腕上鼠标备份_20261230_204728.json」改为「20261230_204728_腕控PC备份.json」，日期时间那串数字放到最前面、下划线后再写「腕控PC备份」，按文件名排列就能直接按时间找。",
            "旧备份完全兼容：旧目录「下载/腕上PC/备份」与旧命名备份仍照常扫出、可导入可删除，不改动、不迁移已有文件；导入列表仍按修改时间倒序排列。",
            "签名与 HID 描述符不变，可直接覆盖安装、原有设置不丢。"
        )),
        VersionLog("9.9.1", 9910, 129, listOf(
            "修复小米 Watch 5 等 Android 12+ Wear OS 手表「应用内蓝牙完全扫不到设备」：去掉定位权限 ACCESS_FINE_LOCATION / ACCESS_COARSE_LOCATION 的 maxSdkVersion=30 限制并新增 BLUETOOTH_ADVERTISE，进蓝牙页与点扫描时主动成对申请定位权限，解决系统权限设置里显示「没有权限」、想开也开不了的问题（只用它列设备，不获取也不推导位置）。",
            "新增「小米 Watch 5 模式」（设置→蓝牙与连接，默认关；蓝牙设备管理页也可一键切换）：开启后「开启蓝牙」直接跳系统蓝牙设置，绕开部分手表 ACTION_REQUEST_ENABLE 的假开启；扫描前申请系统「是否允许手表在 120 秒内对其他蓝牙设备可见」弹窗，并同时进行经典蓝牙发现与 BLE 双通道扫描，10 秒无结果给出系统配对引导。",
            "蓝牙状态实时同步：监听系统蓝牙开关广播，系统关蓝牙立即清空列表并停扫描，从系统蓝牙设置返回自动复查开关状态，避免假开启残留。",
            "其他手表保持默认「关」不受影响；新增设置首页「蓝牙与连接」分类卡片与帮助说明；签名与 HID 描述符不变，可直接覆盖安装、原有设置不丢。"
        )),
        VersionLog("10.0.0", 10000, 130, listOf(
            "新增「自动连蓝牙」开关（设置→蓝牙与连接，默认关）：打开后进入本 App 约 2.6 秒自动回连上次连过的电脑；从未连过则挑一台已配对电脑连接，不会自动连手机，避免抢占蓝牙通道；关闭后恢复手动连接。",
            "「小米手表模式」不再限定 Watch 5，覆盖小米/红米手表全系：检测到小米手表时自动开启，手动关闭后尊重用户选择不再自动覆盖，恢复默认会重新自动适配；新手引导页同步加入小米手表建议提示。",
            "蓝牙设备管理页的「小米手表模式」按钮移到「连接不上请看」提示最底部，不再占用上方常用操作区；设置首页「蓝牙与连接」小字与帮助文案同步更新。",
            "延续 v9.9.1 的小米手表蓝牙扫描修复（定位权限补齐、120 秒可见弹窗与经典/BLE 双通道扫描）；签名与 HID 描述符不变，可直接覆盖安装、原有设置不丢。"
        ))
    )

    /** 实际供 App 使用的内置日志：只保留最近 MAX_LOCAL_LOGS 份，控制体积 */
    val ALL: List<VersionLog> = ALL_LOGS.takeLast(MAX_LOCAL_LOGS)

    private val main = Handler(Looper.getMainLooper())

    /** 运行时读取真实安装版本(测试版打成 8001 时这里就是 8001，不读硬编码常量) */
    fun currentCode(context: Context): Int = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode
    } catch (e: Throwable) {
        AppInfo.VERSION_CODE
    }

    fun currentName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: AppInfo.VERSION_NAME
    } catch (e: Throwable) {
        AppInfo.VERSION_NAME
    }

    /** 日志起始版本：测试版若有覆盖则用它(模拟旧版本)，否则用真实安装版本 */
    fun logStartCode(context: Context): Int =
        if (TEST_START_CODE > 0) TEST_START_CODE else currentCode(context)

    /** 日志页顶部显示的「当前版本名」：测试版覆盖时显示模拟版本名 */
    fun logStartName(context: Context): String =
        if (TEST_START_CODE > 0) "8.0.1" else currentName(context)

    /** 本地兜底：从起始版本往后(比它新的)，从旧到新 */
    private fun localUpdates(context: Context): List<VersionLog> {
        val code = logStartCode(context)
        return ALL.filter { it.versionCode > code }
    }

    /**
     * 入口是否显示：错过 >= 2 个版本才显示(只差一个或已是最新就隐藏)。
     * 入口判断用本地即可(本地数据一定在)，不必联网。
     */
    fun shouldShowEntry(context: Context): Boolean = localUpdates(context).size >= 2

    /**
     * 联网优先加载日志列表(最近 MAX_LOCAL_LOGS 个版本，升序)，主线程回调。
     * cb(list, fromRemote): fromRemote=true 表示用的是网上数据；false 表示回退本地兜底。
     * 8.9.0：日志页改为展示「最近 MAX_LOCAL_LOGS 个版本」的完整历史日志，不再只按当前版本截取（9.4.0 起 MAX=20）。
     */
    fun load(context: Context, cb: (List<VersionLog>, Boolean) -> Unit) {
        Thread {
            val fired = AtomicBoolean(false)
            val urls = listOf(CHANGELOG_URL, CHANGELOG_URL_BACKUP)
            urls.map { url ->
                Thread {
                    val json = tryHttp(url)
                    if (json.isNullOrBlank()) return@Thread
                    val parsed = try { parse(json) } catch (e: Throwable) {
                        Log.w(TAG, "网上日志解析失败: $url", e)
                        null
                    }
                    // 至少要有多条版本记录才认为网上数据可用(避免残缺数据顶掉本地)
                    if (parsed.isNullOrEmpty() || parsed.size < 2) return@Thread
                    // 两个源谁先拿到可用数据谁说了算，只回调一次
                    if (!fired.compareAndSet(false, true)) return@Thread
                    main.post { cb(parsed.takeLast(MAX_LOCAL_LOGS), true) }
                }.apply { start() }
            }
            // 兜底：9 秒内没有任何源拿到可用数据 → 回退本地(只回调一次)
            val deadline = System.currentTimeMillis() + 9000
            while (!fired.get() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100) } catch (e: InterruptedException) { break }
            }
            if (!fired.get() && fired.compareAndSet(false, true)) {
                main.post { cb(ALL.takeLast(MAX_LOCAL_LOGS), false) }
            }
        }.start()
    }

    private fun parse(json: String): List<VersionLog> {
        val arr = JSONObject(json).optJSONArray("versions") ?: return emptyList()
        val out = mutableListOf<VersionLog>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val items = mutableListOf<String>()
            o.optJSONArray("items")?.let { ia ->
                for (j in 0 until ia.length()) {
                    val s = ia.optString(j, "")
                    if (s.isNotBlank()) items.add(s)
                }
            }
            out.add(
                VersionLog(
                    versionName = o.optString("versionName", ""),
                    versionCode = o.optInt("versionCode", -1),
                    build = o.optInt("build", -1),
                    items = items
                )
            )
        }
        return out
    }

    private fun tryHttp(url: String): String? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 4500
        conn.readTimeout = 7000
        conn.requestMethod = "GET"
        conn.inputStream.use { it.bufferedReader(Charsets.UTF_8).readText() }
    } catch (e: Throwable) {
        Log.w(TAG, "请求失败: $url", e)
        null
    }
}
