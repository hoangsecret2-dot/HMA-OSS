package org.frknkrc44.hma_oss.zygote.hook

import android.Manifest
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ParceledListSlice
import android.os.Binder
import android.os.Build
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.common.Constants.VENDING_PACKAGE_NAME
import icu.nullptr.hidemyapplist.common.Utils.getPackageInfoCompat
import icu.nullptr.hidemyapplist.common.Utils.getUserFromCallingUid
import org.frknkrc44.hma_oss.zygote.service.HookData
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.firstOrNullWithType
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.PackageManagerUtils.callerHasPermission
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.dumpArgs
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getObjectField
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.setObjectField
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.PACKAGE_INSTALLER_SERVICE_CLASS
import java.lang.reflect.Constructor

abstract class InstallerHookTargetBase : IFrameworkHook {
    companion object {
        private const val FAKE_NONEXISTENT_PACKAGE = "android.nonexistent.pkg"
    }

    override val TAG = "InstallerHookCommon"

    abstract val packageInstallSourceInfoConstructor: Constructor<*>?
    abstract val fakeSystemPackageInstallSourceInfo: Any?
    abstract fun fakeUserPackageInstallSourceInfo(caller: String, callingUserId: Int): Any?

    protected val psPackageInfo by lazy {
        try {
            pms.getPackageInfoCompat(
                VENDING_PACKAGE_NAME,
                PackageManager.GET_SIGNING_CERTIFICATES.toLong(),
                0
            )
        } catch (_: Throwable) {
            null
        }
    }

    override fun load() {
        hooker.apply {
            if (pmn != null) {
                hookBefore(
                    pmn!!.javaClass.name,
                    "getInstallerForPackage",
                ) { methodName, frame, hookData ->
                    applyInstallerHiding(
                        methodName,
                        Binder.getCallingUid(),
                        { frame.getArgument(1) as? String },
                    ) { _, _, ret ->
                        when (ret) {
                            Constants.FAKE_INSTALLATION_SOURCE_USER -> hookData.result = VENDING_PACKAGE_NAME
                            Constants.FAKE_INSTALLATION_SOURCE_SYSTEM -> hookData.result = "preload"
                        }
                    }
                }
            }

            hookBefore(
                PACKAGE_INSTALLER_SERVICE_CLASS,
                "createSession",
            ) { methodName, frame, _ ->
                val callingUid = Binder.getCallingUid()
                if (callingUid == Constants.UID_SYSTEM || callingUid == 0) return@hookBefore

                val params = frame.dumpArgs().firstOrNullWithType<PackageInstaller.SessionParams>()
                    ?: return@hookBefore
                val targetApp = getObjectField(
                    params,
                    "appPackageName",
                    PackageInstaller.SessionParams::class.java,
                ) as? String
                if (targetApp.isNullOrEmpty()) return@hookBefore

                val caller = getPackagesForUidLocal(callingUid).firstOrNull {
                    service.shouldHide(it, targetApp)
                } ?: return@hookBefore

                logD(TAG) { "@$methodName: masking session appPackageName $targetApp for $caller" }
                setObjectField(
                    params,
                    "appPackageName",
                    FAKE_NONEXISTENT_PACKAGE,
                    PackageInstaller.SessionParams::class.java,
                )
                service.increasePMFilterCount(caller)
            }

            hookAfter(
                PACKAGE_INSTALLER_SERVICE_CLASS,
                "getSessionInfo",
            ) { methodName, _, hookData ->
                val info = hookData.result as? PackageInstaller.SessionInfo ?: return@hookAfter
                val caller = getPackagesForUidLocal().firstOrNull {
                    service.isHookEnabled(it)
                } ?: return@hookAfter

                if (service.shouldHideMultiple(caller, info.appPackageName, info.installerPackageName)) {
                    logD(TAG) { "@$methodName: session hidden from $caller" }
                    hookData.result = null
                    service.increasePMFilterCount(caller)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                hookAfter(
                    PACKAGE_INSTALLER_SERVICE_CLASS,
                    "getAllSessions",
                ) { methodName, _, hookData ->
                    filterSessionList(methodName, hookData)
                }
            }

            hookAfter(
                PACKAGE_INSTALLER_SERVICE_CLASS,
                "getStagedSessions",
            ) { methodName, _, hookData ->
                filterSessionList(methodName, hookData)
            }
        }
    }

    private fun filterSessionList(methodName: String, hookData: HookData) {
        val caller = getPackagesForUidLocal().firstOrNull {
            service.isHookEnabled(it)
        } ?: return

        @Suppress("UNCHECKED_CAST")
        val session = hookData.result as? ParceledListSlice<PackageInstaller.SessionInfo> ?: return
        val filtered = session.list.filterNot {
            service.shouldHideMultiple(caller, it.appPackageName, it.installerPackageName)
        }

        val filterCount = session.list.size - filtered.size
        if (filterCount > 0) {
            logD(TAG) { "@$methodName: $filterCount entries hidden from $caller" }
            hookData.result = ParceledListSlice(filtered)
            service.increasePMFilterCount(caller, filterCount)
        }
    }

    inline fun applyInstallerHiding(
        methodName: String,
        callingUid: Int,
        findTargetApp: () -> String?,
        applyReturnValue: (caller: String, callingUser: Int, ret: Int) -> Unit,
    ) {
        if (callingUid == Constants.UID_SYSTEM) return

        val callingApps = getPackagesForUidLocal(callingUid)
        val callingUser = getUserFromCallingUid(callingUid)

        val query = findTargetApp() ?: return

        for (caller in callingApps) {
            val isHide = service.shouldHideInstallationSource(caller, query, callingUser)
            if (isHide == Constants.FAKE_INSTALLATION_SOURCE_DISABLED) continue

            logD(TAG) { "@$methodName: Applied installer hiding for $caller - $callingUid => $isHide" }

            applyReturnValue(caller, callingUser, isHide)

            service.increaseInstallerFilterCount(caller)
            break
        }
    }

    fun getOriginatingPackageName(caller: String, callingUserId: Int): String? {
        val hasPerm = callerHasInstallPermission(caller, callingUserId)
        return if (hasPerm) VENDING_PACKAGE_NAME else null
    }

    private fun callerHasInstallPermission(caller: String, callingUserId: Int) =
        pms.callerHasPermission(
            Manifest.permission.INSTALL_PACKAGES, caller, callingUserId)
}
