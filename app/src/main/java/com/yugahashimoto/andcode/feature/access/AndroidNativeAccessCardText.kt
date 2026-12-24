package com.yugahashimoto.andcode.feature.access

import android.content.Context
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.locale.AppLanguage

/** [NativeAccessCardText] from the app's strings, in the language the user picked. */
class AndroidNativeAccessCardText(
    private val context: Context,
) : NativeAccessCardText {
    private val text: Context get() = AppLanguage.current(context)

    override fun tag(tool: NativeTool): String =
        text.getString(
            when (tool) {
                NativeTool.ANDROID_INSTALL_APK -> R.string.native_access_tool_install_apk
                NativeTool.WATCH_FILE -> R.string.native_access_tool_watch_file
                NativeTool.READ_FILES -> R.string.native_access_tool_read_files
            },
        )

    override fun details(
        path: String,
        alwaysPattern: String,
    ): List<String> = listOf(path, text.getString(R.string.native_access_card_always_scope, alwaysPattern))
}
