/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.utils

import android.content.Context
import android.os.Build
import com.blankj.utilcode.util.AppUtils
import com.blankj.utilcode.util.DeviceUtils
import com.termux.shared.android.PackageUtils
import com.termux.shared.termux.TermuxConstants
import com.termux.shared.termux.TermuxUtils
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.app.IDEApplication
import com.tom.rv2ide.app.configuration.IDEBuildConfigProvider
import com.tom.rv2ide.buildinfo.BuildInfo

/** @author Akash Yadav */
object BuildInfoUtils {

  private val BUILD_INFO_HEADER by lazy {
    val map =
        mapOf(
            "Version" to "v${BuildInfo.VERSION_NAME_SIMPLE} (${AppUtils.getAppVersionCode()})",
            "Variant" to
                "${IDEBuildConfigProvider.getInstance().cpuAbiName} (${BuildConfig.BUILD_TYPE})",
            "Build type" to getBuildType(),
            "SDK Version" to Build.VERSION.SDK_INT,
            "Supported ABIs" to "[${Build.SUPPORTED_ABIS.joinToString(separator = ", ")}]",
            "Manufacturer" to DeviceUtils.getManufacturer(),
            "Device" to DeviceUtils.getModel(),
        )
    map.entries
        .joinToString(separator = System.lineSeparator()) { "${it.key} : ${it.value}" }
        .trim()
  }

  @JvmStatic
  fun getBuildInfoHeader(): String {
    return BUILD_INFO_HEADER
  }

  private fun getBuildType() = getBuildType(IDEApplication.instance)

  fun getBuildType(@Suppress("UNUSED_PARAMETER") context: Context) = "OFFICIAL"

  /**
   * CURSED Android Code Studio build verification status.
   */
  @JvmStatic
  fun isOfficialBuild(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true
}
