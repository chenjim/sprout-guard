package com.tjz.padguard.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartAppClassifierTest {

    @Test
    fun defaultCategoriesAreTwoCharAndStudyIsUnlimitedWhileOthersAre20m20m() {
        val defaults = CategoryConfig.defaults()
        assertEquals(listOf("学习", "音频", "视频", "游戏", "工具"), defaults.map { it.name })

        val study = defaults.first { it.id == CategoryConfig.ID_STUDY }
        assertTrue(study.ruleForScenario(SpecialScenario.KEY_WEEKDAY).isCompletelyUnlimited)

        defaults.filter { it.id != CategoryConfig.ID_STUDY }.forEach { cat ->
            val r = cat.ruleForScenario(SpecialScenario.KEY_WEEKDAY)
            assertEquals("Category ${cat.name} single limit should be 20m", 20 * 60, r.singleSessionLimitSec)
            assertEquals("Category ${cat.name} cooldown should be 20m", 20 * 60, r.cooldownSec)
        }
    }

    @Test
    fun classifiesCommonChineseAppsVariantsAndNativeCategories() {
        assertEquals(CategoryConfig.ID_AUDIO, SmartAppClassifier.classify("com.tencent.qqmusic", "QQ音乐"))
        assertEquals(CategoryConfig.ID_AUDIO, SmartAppClassifier.classify("com.ximalaya.ting.android", "喜马拉雅FM"))
        assertEquals(CategoryConfig.ID_AUDIO, SmartAppClassifier.classify("com.netease.cloudmusic", "网易云音乐"))

        assertEquals(CategoryConfig.ID_REWARD, SmartAppClassifier.classify("com.tencent.qqlive", "腾讯视频"))
        assertEquals(CategoryConfig.ID_REWARD, SmartAppClassifier.classify("com.qiyi.video.pad", "爱奇艺HD"))
        assertEquals(CategoryConfig.ID_REWARD, SmartAppClassifier.classify("com.xingin.xhs", "小红书"))
        assertEquals(CategoryConfig.ID_REWARD, SmartAppClassifier.classify("com.ss.android.ugc.aweme.lite", "抖音极速版"))

        assertEquals(CategoryConfig.ID_STUDY, SmartAppClassifier.classify("com.xueersi.parentsmeeting", "学而思网校"))
        assertEquals(CategoryConfig.ID_STUDY, SmartAppClassifier.classify("com.yuanfudao.tutor", "猿辅导"))
        assertEquals(CategoryConfig.ID_STUDY, SmartAppClassifier.classify("com.talk51.dasheng", "51Talk"))
        assertEquals(CategoryConfig.ID_STUDY, SmartAppClassifier.classify("com.vipkid.app", "VIPKid"))
        assertEquals(CategoryConfig.ID_STUDY, SmartAppClassifier.classify("com.youdao.dict", "网易有道词典"))

        assertEquals(CategoryConfig.ID_TOOLS, SmartAppClassifier.classify("cn.wps.moffice_eng", "WPS Office"))

        // 未知小众游戏通过 Android 原生 CATEGORY_GAME 自动归类
        assertEquals(
            CategoryConfig.ID_GAMES,
            SmartAppClassifier.classify("com.indie.unknown.puzzle", "神秘方块", androidCategory = SmartAppClassifier.CAT_GAME)
        )
    }
}
