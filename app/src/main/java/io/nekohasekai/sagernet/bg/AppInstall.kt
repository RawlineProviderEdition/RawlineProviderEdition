package app.rawline.mobile.bg

import android.content.pm.PackageManager
import android.os.Build
import app.rawline.mobile.ktx.app

object AppInstall {

    /** Changes with every install of the app, a reinstall of the same version included; an update ends the process. */
    val version: String by lazy {
        val pm = app.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getPackageInfo(app.packageName, 0)
        }
        info.lastUpdateTime.toString()
    }
}
