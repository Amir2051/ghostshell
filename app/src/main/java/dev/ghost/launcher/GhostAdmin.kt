package dev.ghost.launcher

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context

/** Device admin with only the "lock the screen" policy, so GHOST can lock the tablet on command. */
class GhostAdmin : DeviceAdminReceiver() {
    companion object {
        fun component(ctx: Context) = ComponentName(ctx, GhostAdmin::class.java)
        fun active(ctx: Context) = ctx.getSystemService(DevicePolicyManager::class.java).isAdminActive(component(ctx))
        fun lock(ctx: Context): Boolean {
            if (!active(ctx)) return false
            ctx.getSystemService(DevicePolicyManager::class.java).lockNow()
            return true
        }
    }
}
