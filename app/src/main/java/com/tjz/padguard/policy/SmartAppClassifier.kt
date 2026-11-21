package com.tjz.padguard.policy

import android.content.pm.ApplicationInfo

/**
 * 三层低维护智能应用分类引擎（开箱一键扫描 + 应用管理随时扫描）：
 * 1. 核心高频国内 App 精确/前缀表（覆盖学而思、猿辅导、51Talk、VIPKid、QQ音乐、喜马拉雅、网易云、腾讯视频、爱奇艺、小红书、抖音、WPS 等）
 * 2. 包名与中文名模糊关键词（自动通吃 Pad 版 / HD 版 / 极速版 / 渠道服变种）
 * 3. Android 原生 ApplicationInfo.category 与 FLAG_IS_GAME 兜底（零维护自动捕获海量新游戏与音视频）
 */
object SmartAppClassifier {

    // 同步维护与 ApplicationInfo.CATEGORY_* 一致的常量，便于纯 JVM 单元测试运行
    const val CAT_UNDEFINED = -1
    const val CAT_GAME = 0
    const val CAT_AUDIO = 1
    const val CAT_VIDEO = 2
    const val CAT_PRODUCTIVITY = 7

    private val STUDY_PKG_HINTS = listOf(
        "xueersi", "xes", "yuanfudao", "fenbi", "51talk", "vipkid", "zuoyebang",
        "ihuman", "hongen", "banyu", "ipalfish", "duolingo", "baicizhan", "shanbay",
        "youdao.dict", "kingsoft.iciba", "eudic", "lingochamp", "liulishuo", "kaishu.learn",
        "zebra", "banma", "gaotu", "xdf", "koolearn", "codemao", "hetao", "scratch",
        "anki", "quizlet", "khanacademy", "readboy", "eebbk", "study"
    )
    private val STUDY_LABEL_HINTS = listOf(
        "学而思", "猿辅导", "51talk", "vipkid", "作业帮", "洪恩", "伴鱼", "多邻国",
        "百词斩", "扇贝", "有道词典", "词典", "词霸", "欧路", "英语", "口语",
        "识字", "拼音", "围棋", "编程", "网课", "斑马", "高途", "新东方", "流利说",
        "小猿", "口算", "背单词", "古诗", "绘本", "点读"
    )

    private val AUDIO_PKG_HINTS = listOf(
        "tencent.qqmusic", "ximalaya", "netease.cloudmusic", "kugou", "kuwo",
        "kaishu", "qingting", "lazyaudio", "lizhi", "spotify", "apple.android.music",
        "miui.player", "changba", "boke", "podcast", "fm."
    )
    private val AUDIO_LABEL_HINTS = listOf(
        "qq音乐", "喜马拉雅", "玛雅fm", "网易云音乐", "酷狗", "酷我", "凯叔",
        "蜻蜓fm", "懒人听书", "荔枝", "听书", "音乐", "电台", "fm", "故事"
    )

    private val VIDEO_PKG_HINTS = listOf(
        "tencent.qqlive", "qiyi.video", "iqiyi", "youku", "bilibili", "danmaku.bili",
        "hunantv", "mgtv", "cctv", "yangshipin", "xingin.xhs", "ss.android.ugc.aweme",
        "smile.gifmaker", "kuaishou", "ss.android.article.video", "youtube", "netflix",
        "disneyplus", "sohu.sohuvideo", "le123", "acfun", "douyu", "huya"
    )
    private val VIDEO_LABEL_HINTS = listOf(
        "腾讯视频", "爱奇艺", "优酷", "哔哩哔哩", "bilibili", "芒果tv", "央视频",
        "小红书", "抖音", "快手", "西瓜视频", "youtube", "视频", "动漫", "动画", "影院"
    )

    private val GAME_PKG_HINTS = listOf(
        "tencent.tmgp", "mihoyo", "netease.party", "netease.hyxd", "netease.mrzh",
        "miniworld", "mojang.minecraft", "supercell", "outfit7", "babybus",
        "popcap", "rovio", "kiloo", "imangi", "gameloft", "roblox", "lilithgame",
        "hypergryph", "kurogame", "xd.taptap"
    )
    private val GAME_LABEL_HINTS = listOf(
        "王者荣耀", "和平精英", "原神", "蛋仔", "我的世界", "迷你世界", "植物大战僵尸",
        "汤姆猫", "宝宝巴士", "地铁跑酷", "贪吃蛇", "消消乐", "保卫萝卜", "游戏", "象棋", "五子棋"
    )

    private val TOOLS_PKG_HINTS = listOf(
        "cn.wps.moffice", "microsoft.office", "microsoft.word", "microsoft.excel",
        "evernote", "yinxiang", "notion", "flomo", "xmind", "camscanner", "intsig",
        "camera", "gallery", "photos", "dialer", "contacts", "mms", "messaging",
        "calculator", "calendar", "notes", "memo", "recorder", "compass", "weather",
        "deskclock", "clock", "translate", "baidu.netdisk", "alicloud"
    )
    private val TOOLS_LABEL_HINTS = listOf(
        "wps", "office", "word", "excel", "文档", "笔记", "备忘录", "便签",
        "计算器", "日历", "相机", "相册", "图库", "电话", "拨号", "短信", "信息",
        "翻译", "扫描", "录音", "天气", "时钟", "闹钟", "思维导图"
    )

    /** Android 端直接传入 ApplicationInfo 分类 */
    @Suppress("DEPRECATION")
    fun classifyAppInfo(appInfo: ApplicationInfo, appLabel: String): String? {
        val isLegacyGame = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
        return classify(
            packageName = appInfo.packageName,
            appLabel = appLabel,
            androidCategory = appInfo.category,
            isLegacyGame = isLegacyGame
        )
    }

    /** 纯 Kotlin 分类入口（纯 JVM 单元测试可直接调用），返回默认分类 ID 或 null（未命中） */
    fun classify(
        packageName: String,
        appLabel: String,
        androidCategory: Int = CAT_UNDEFINED,
        isLegacyGame: Boolean = false
    ): String? {
        val pkg = packageName.lowercase()
        val label = appLabel.lowercase()

        // 1. 优先精确/关键词命中：学习 > 音频 > 视频 > 游戏 > 工具
        if (matchesAny(pkg, STUDY_PKG_HINTS) || matchesAny(label, STUDY_LABEL_HINTS)) {
            return CategoryConfig.ID_STUDY
        }
        if (matchesAny(pkg, AUDIO_PKG_HINTS) || matchesAny(label, AUDIO_LABEL_HINTS)) {
            return CategoryConfig.ID_AUDIO
        }
        if (matchesAny(pkg, VIDEO_PKG_HINTS) || matchesAny(label, VIDEO_LABEL_HINTS)) {
            return CategoryConfig.ID_REWARD
        }
        if (matchesAny(pkg, GAME_PKG_HINTS) || matchesAny(label, GAME_LABEL_HINTS)) {
            return CategoryConfig.ID_GAMES
        }
        if (matchesAny(pkg, TOOLS_PKG_HINTS) || matchesAny(label, TOOLS_LABEL_HINTS)) {
            return CategoryConfig.ID_TOOLS
        }

        // 2. Android 系统原生分类兜底（自动覆盖未知变种与新装游戏/音视频）
        if (isLegacyGame || androidCategory == CAT_GAME) return CategoryConfig.ID_GAMES
        return when (androidCategory) {
            CAT_AUDIO -> CategoryConfig.ID_AUDIO
            CAT_VIDEO -> CategoryConfig.ID_REWARD
            CAT_PRODUCTIVITY -> CategoryConfig.ID_TOOLS
            else -> null
        }
    }

    private fun matchesAny(target: String, hints: List<String>): Boolean {
        if (target.isBlank()) return false
        return hints.any { target.contains(it) }
    }
}
