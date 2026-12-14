package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.runtime.PermissionResponse

/**
 * Approvals the app raises itself, for a call no runtime made: an agent asking to reach another
 * chat, or one of AndCode's own tools asking to reach a path outside `/workspace`. The chat, the
 * inbox and the notification answer one through the same path as any other permission; when its
 * id belongs here, the answer goes to the service that waits for it instead of to a runtime, which
 * knows nothing about it.
 */
interface AppApprovals {
    /** Whether [permissionId] names one of these approvals, waiting, answered or expired. */
    fun owns(permissionId: String): Boolean

    /**
     * Answers [permissionId]; false when it is none of these, or was already answered. [remember]
     * with [PermissionResponse.REJECT] is "Deny always", for an approval that offers it.
     */
    suspend fun respond(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean = false,
    ): Boolean

    companion object {
        /** Every agent-chat approval's id starts with this. */
        const val ID_PREFIX = "agentchat-"

        /** Every native tool access approval's id starts with this. */
        const val NATIVE_ACCESS_ID_PREFIX = "nativeaccess-"

        /** Whether [permissionId] was given out for one of these approvals, whether or not it is still known. */
        fun isAppRaised(permissionId: String): Boolean =
            permissionId.startsWith(ID_PREFIX) || permissionId.startsWith(NATIVE_ACCESS_ID_PREFIX)
    }
}

/** Several services' approvals as one: each answer goes to the service that owns its id. */
class AppApprovalsGroup(
    private val members: List<AppApprovals>,
) : AppApprovals {
    override fun owns(permissionId: String): Boolean = members.any { it.owns(permissionId) }

    override suspend fun respond(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): Boolean = members.firstOrNull { it.owns(permissionId) }?.respond(permissionId, response, remember) == true
}
