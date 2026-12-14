package com.yugahashimoto.andcode.feature.access

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/** The user's saved rules for AndCode's own tools. */
interface NativeAccessRules {
    val rules: StateFlow<List<AccessRule>>

    /** Saves [rule]; one with the same tool and pattern is replaced, so a path is never both allowed and denied. */
    fun save(rule: AccessRule)

    fun remove(rule: AccessRule)
}

/**
 * The rules in a file of the app's own storage. It is outside the guest's rootfs, so no agent can
 * read or write it: the only way a rule is made is the user's answer or the settings screen.
 */
class FileNativeAccessRules(
    private val file: File,
) : NativeAccessRules {
    private val serializer = ListSerializer(AccessRule.serializer())
    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow(load())
    override val rules: StateFlow<List<AccessRule>> = state.asStateFlow()

    override fun save(rule: AccessRule) {
        update { current -> current.filterNot { it.tool == rule.tool && it.pattern == rule.pattern } + rule }
    }

    override fun remove(rule: AccessRule) {
        update { current -> current - rule }
    }

    private fun update(change: (List<AccessRule>) -> List<AccessRule>) {
        synchronized(this) {
            state.update(change)
            write(state.value)
        }
    }

    private fun load(): List<AccessRule> =
        runCatching { if (file.isFile) json.decodeFromString(serializer, file.readText()) else emptyList() }
            .getOrDefault(emptyList())
            .filter { NativeAccessPolicy.isValidPattern(it.pattern) }

    private fun write(rules: List<AccessRule>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(serializer, rules))
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }
}
