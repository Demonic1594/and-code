package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.runtime.PermissionResponse

/**
 * Approvals the app raises itself, for a call no runtime made: an agent asking to reach another
 * chat. The chat, the inbox and the notification answer one through the same path as any other
 * permission; when its id belongs here, the answer goes to the service that waits for it instead of
 * to a runtime, which knows nothing about it.
 */
interface AppApprovals {
    /** Whether [permissionId] names one of these approvals, waiting, answered or expired. */
    fun owns(permissionId: String): Boolean

    /** Answers [permissionId]; false when it is none of these, or was already answered. */
    suspend fun respond(
        permissionId: String,
        response: PermissionResponse,
    ): Boolean

    companion object {
        /** Every one of these ids starts with this, whoever waits on the answer. */
        const val ID_PREFIX = "agentchat-"

        /** Whether [permissionId] was given out for one of these approvals, whether or not it is still known. */
        fun isAppRaised(permissionId: String): Boolean = permissionId.startsWith(ID_PREFIX)
    }
}
