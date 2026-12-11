package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.data.settings.SavedPrompt

/**
 * The open project's saved prompts (files in `.andcode/prompts/`) as the settings screen shows them.
 *
 * [name] is the project's folder name, or null when no project is open. [editable] is whether files
 * can be made and opened in it from the app: only a runtime on this phone allows that.
 */
data class ProjectPromptsState(
    val name: String? = null,
    val prompts: List<SavedPrompt> = emptyList(),
    val editable: Boolean = false,
)
