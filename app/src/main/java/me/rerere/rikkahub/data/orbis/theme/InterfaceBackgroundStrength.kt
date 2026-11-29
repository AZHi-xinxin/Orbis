package me.rerere.rikkahub.data.orbis.theme

internal fun validateInterfaceBackgroundStrength(strength: Float) {
    require(strength.isFinite() && strength in 0f..1f) { "theme_interface_strength_invalid" }
}

internal fun ThemeState.validateInterfaceBackgroundStrength() {
    check(interfaceBackgroundStrength.size <= 30) { "theme_store_invalid" }
    interfaceBackgroundStrength.forEach { (id, strength) ->
        check(entries.any { it.id == id }) { "theme_store_invalid" }
        validateInterfaceBackgroundStrength(strength)
    }
}

/** Scale only interface backgrounds. Wallpaper, ink, bubbles and chat chrome remain authored. */
internal fun ThemePackage.withInterfaceBackgroundStrength(strength: Float): ThemePackage {
    validateInterfaceBackgroundStrength(strength)
    val ui = interfaceTheme ?: return this
    if (strength == 1f) return this
    fun ThemeSurface.scaled() = copy(opacity = opacity * strength)
    // Backend chrome can inherit chat chrome. Resolve that inheritance into interface-only
    // fields before scaling, so the shared chat surface itself is never modified.
    fun chromeSurface(role: String) = (ui.surfaces()[role] ?: chrome.surfaceFor(role) ?: ui.surface ?: ThemeSurface()).scaled()
    return copy(interfaceTheme = ui.copy(
        surface = (ui.surface ?: ThemeSurface()).scaled(),
        drawer = ui.drawer?.scaled(),
        composerPanel = ui.composerPanel?.scaled(),
        navigation = ui.navigation?.scaled(),
        card = ui.card?.scaled(),
        header = chromeSurface("header"),
        dock = chromeSurface("dock"),
        star = chromeSurface("star"),
    ))
}
