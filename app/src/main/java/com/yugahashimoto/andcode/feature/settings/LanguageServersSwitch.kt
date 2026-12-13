package com.yugahashimoto.andcode.feature.settings

/** What moving the language servers switch means. */
internal enum class LanguageServersSwitch {
    TurnOn,
    TurnOff,
    InstallFirst,
}

/**
 * The switch turns on only once there is a server to run. Without one it asks for the download
 * instead and stays off: switched on, the files server would start nothing and say so on every call.
 */
internal fun languageServersSwitch(
    checked: Boolean,
    installed: Boolean,
): LanguageServersSwitch =
    when {
        !checked -> LanguageServersSwitch.TurnOff
        installed -> LanguageServersSwitch.TurnOn
        else -> LanguageServersSwitch.InstallFirst
    }
