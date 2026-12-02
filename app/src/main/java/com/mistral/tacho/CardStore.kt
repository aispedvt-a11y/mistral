package com.mistral.tacho

import com.mistral.tacho.tacho.CardParser

/** Остання зчитана картка (в пам'яті процесу) — для вкладки «Стан водія». */
object CardStore {
    var info: CardParser.CardInfo? = null
}
