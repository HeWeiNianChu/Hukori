package com.hewei.hukori.runtime

import com.hewei.hukori.model.ScreenNode

/** Extra-data reads are separate Binder calls; never apply offsets to changed text/geometry. */
object ScreenToolCharacters {
    fun merge(original: ScreenNode, located: ScreenNode): ScreenNode = original.copy(characterBounds =
        located.characterBounds.takeIf {
            original.key == located.key && original.text == located.text && original.password == located.password &&
                original.visible == located.visible && original.packageName == located.packageName &&
                original.className == located.className &&
                original.boundsInScreen == located.boundsInScreen && original.visibleRegions == located.visibleRegions
        })
}
