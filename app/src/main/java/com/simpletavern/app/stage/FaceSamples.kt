package com.simpletavern.app.stage

import com.simpletavern.app.stage.scene.CardPrint.Suit

/**
 * Made-up messages for checking card face layout until the stage reads real sessions (dev-plan stage 2).
 * Pick one for the scene's top card with the `face` intent extra; SceneScreenshotTest prints them all.
 */
object FaceSamples {
    class Sample(val name: String, val index: Int, val suit: Suit, val markdown: String)

    val all = listOf(
        Sample(
            "opening", 1, Suit.CHARACTER,
            "灯从头顶落下来，照在这张牌上。\n\n金边应当在它转动时亮一下，又暗下去；纸面是*哑*的，只有一层很薄的光。\n\n这是牌桌上的第一张牌。",
        ),
        Sample(
            "roleplay", 137, Suit.CHARACTER,
            """
            *她把伞收起来，抖掉上面的雨水，靠在门边。*

            “你来得比我想的早。”她说，“码头那边的灯还没亮，船也还没到。”

            *炉子上的水开了。她没去管，只是把一封信推到桌子另一头，信封上的蜡封已经裂了一道。*

            “这是今天早上塞在门缝里的。没有署名，字迹我也认不出来。可是里面写的那件事，**只有我们两个知道**。”

            她停了一下，像是在等你先开口。窗外有人推着车经过，轮子压过石板路，声音一直响到巷子尽头。

            “所以我想问你——这几天，你有没有跟别人提起过灯塔的事？”

            *她的手指在桌面上轻轻敲着，一下，两下，然后停住了。*
            """.trimIndent(),
        ),
        Sample(
            "markdown", 42, Suit.CHARACTER,
            """
            # 第三夜
            ## 补给清单

            出发前要准备的东西：

            - 灯油两瓶
            - 绳子，**至少二十米**
            - ~~旧地图~~ 新绘的那张

            1. 先去钟楼
            2. 再绕到河边

            > 不要在天黑以后过桥。
            > ——守桥人

            ---

            暗号是 `北风 / 七`，见到穿灰外套的人再说。

            ```
            route = [钟楼, 河岸, 旧桥]
            ```
            """.trimIndent(),
        ),
        Sample("user", 138, Suit.USER, "*我把信翻过来看了看背面。*\n\n“没有。灯塔的事我谁都没说过。”"),
        Sample(
            "mixed", 1024, Suit.SYSTEM,
            "The tide table says 04:40. 潮水在凌晨四点四十退到最低，那时候礁石会露出来，大概能走二十分钟。\n\nBring the lantern, not the torch — the wind on the causeway is *brutal*.",
        ),
    )

    fun named(name: String?) = all.firstOrNull { it.name == name } ?: all[0]
}
