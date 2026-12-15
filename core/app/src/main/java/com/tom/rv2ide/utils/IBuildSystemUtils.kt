package com.tom.rv2ide.utils

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.managers.PreferenceManager

/** * @Author Tom */
class IBuildSystemUtils {
  companion object {
    fun getNdkVersion(): String? {
      return try {
        val app = BaseApplication.getBaseInstance()
        app?.prefManager?.getString("bs_native_kit_version", null)
      } catch (_: Throwable) {
        null
      }
    }

    fun setNdkVersion(version: String) {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      prefManager.putString("bs_native_kit_version", version)
    }

    fun getCMakeVersion(): String? {
      val prefManager: PreferenceManager = BaseApplication.getBaseInstance().prefManager
      return prefManager.getString("bs_cmake_version", null)
    }

    fun setCMakeVersion(version: String) {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      prefManager.putString("bs_cmake_version", version)
    }

    fun getActiveSdkPlatform(): String? {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      return prefManager.getString("pref_selected_sdk_platform", "34")
    }

    fun setActiveSdkPlatform(version: String) {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      prefManager.putString("pref_selected_sdk_platform", version)
    }

    fun getActiveGradleVersion(): String? {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      return prefManager.getString("pref_selected_gradle_version", "8.13")
    }

    fun setActiveGradleVersion(version: String) {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      prefManager.putString("pref_selected_gradle_version", version)
    }

    fun getActiveJdkVersion(): String? {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      return prefManager.getString("pref_selected_jdk_version", "17")
    }

    fun setActiveJdkVersion(version: String) {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      prefManager.putString("pref_selected_jdk_version", version)
    }
  }
}
