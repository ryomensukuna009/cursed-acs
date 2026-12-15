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

package com.tom.rv2ide.fragments.onboarding

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import android.text.Html
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.URLSpan
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.getSystemService
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.github.appintro.SlidePolicy
import com.tom.rv2ide.R
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.databinding.LayoutOnboardngSetupConfigBinding
import com.tom.rv2ide.models.IdeSetupArgument
import com.tom.rv2ide.ndk.NdkArchiveImporter
import com.tom.rv2ide.ndk.SafeNdkDeleter
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.tasks.runOnUiThread
import com.tom.rv2ide.utils.ConnectionInfo
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess
import com.tom.rv2ide.utils.getConnectionInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * original @author Akash Yadav Modified by Mohammed-baqer-null @
 * https://github.com/Mohammed-baqer-null
 */
class IdeSetupConfigurationFragment : OnboardingFragment(), SlidePolicy {

  private var _content: LayoutOnboardngSetupConfigBinding? = null
  private val content: LayoutOnboardngSetupConfigBinding
    get() = checkNotNull(_content) { "Fragment has been destroyed" }

  private var backgroundDataRestrictionReceiver: BroadcastReceiver? = null
  private var networkStateChangeCallback: NetworkCallback? = null

  companion object {

    @JvmStatic
    fun newInstance(context: Context): IdeSetupConfigurationFragment {
      return IdeSetupConfigurationFragment().also {
        it.arguments =
            Bundle().apply {
              putCharSequence(KEY_ONBOARDING_TITLE, context.getString(R.string.title_install_tools))
              putCharSequence(
                  KEY_ONBOARDING_SUBTITLE,
                  context.getString(R.string.subtitle_install_tools),
              )
              putCharSequence(
                  KEY_ONBOARDING_EXTRA_INFO,
                  Html.fromHtml(
                      context.getString(R.string.msg_install_tools),
                      Html.FROM_HTML_MODE_COMPACT,
                  ),
              )
            }
      }
    }
  }

  private val ndkPickerLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
          installNdkArchiveFromUri(uri)
        }
      }

  @SuppressLint("PrivateResource")
  override fun createContentView(parent: ViewGroup, attachToParent: Boolean) {
    _content = LayoutOnboardngSetupConfigBinding.inflate(layoutInflater, parent, attachToParent)

    content.apply {
      noConnection.root.setText(R.string.msg_no_internet)
      cellularConnection.root.setText(R.string.msg_connected_to_cellular)
      meteredConnection.root.setText(R.string.msg_connected_to_metered_connection)
      backgroundDataRestricted.root.setText(R.string.msg_disable_background_data_restriction)

      btnInstallNdk.setOnClickListener {
        val mimeTypes = arrayOf(
            "application/zip",
            "application/x-zip-compressed",
            "application/gzip",
            "application/x-gzip",
            "application/x-tar",
            "application/x-xz",
            "application/octet-stream",
            "*/*"
        )
        ndkPickerLauncher.launch(mimeTypes)
      }

      setupModeGroup.setOnCheckedChangeListener { _, checkedId ->
        when (checkedId) {
          R.id.mode_skip -> {
            setupOfflineInfoCard.isVisible = true
            (setupOfflineInfoCard.getChildAt(0) as? TextView)?.text =
                "⚡ Skip Installation Selected!\n\nYou can set up Gradle or NDK later via Settings > Build System. Tap Next/Done to start using AndroidCodeStudio immediately without installing tools now."
            connectionInfoContainer.isVisible = false
            autoInstallSwitch.isVisible = false
            sdkVersionLayout.isVisible = false
            jdkVersionLayout.isVisible = false
            ndkVersionLayout.isVisible = false
            installGit.isVisible = false
            installOpenssh.isVisible = false
            setupNdkInstallCard.isVisible = false
          }
          R.id.mode_offline_only -> {
            setupOfflineInfoCard.isVisible = true
            (setupOfflineInfoCard.getChildAt(0) as? TextView)?.text =
                "⚡ Offline NDK Only Selected!\n\nSelect and extract your offline NDK archive (.zip, .tar.xz, .tar.gz) below. Once installed, native C/C++ builds will work immediately without requiring terminal downloads."
            connectionInfoContainer.isVisible = false
            autoInstallSwitch.isVisible = false
            sdkVersionLayout.isVisible = false
            jdkVersionLayout.isVisible = false
            ndkVersionLayout.isVisible = false
            installGit.isVisible = false
            installOpenssh.isVisible = false
            setupNdkInstallCard.isVisible = true
            updateNdkStatus()
          }
          R.id.mode_gradle_only -> {
            setupOfflineInfoCard.isVisible = false
            connectionInfoContainer.isVisible = true
            autoInstallSwitch.isVisible = true
            sdkVersionLayout.isVisible = true
            jdkVersionLayout.isVisible = true
            ndkVersionLayout.isVisible = true
            installGit.isVisible = true
            installOpenssh.isVisible = true
            setupNdkInstallCard.isVisible = false
          }
          else -> {
            setupOfflineInfoCard.isVisible = false
            connectionInfoContainer.isVisible = true
            autoInstallSwitch.isVisible = true
            sdkVersionLayout.isVisible = true
            jdkVersionLayout.isVisible = true
            ndkVersionLayout.isVisible = true
            installGit.isVisible = true
            installOpenssh.isVisible = true
            setupNdkInstallCard.isVisible = true
            updateNdkStatus()
          }
        }
      }
      updateNdkStatus()

      autoInstallSwitch.setOnCheckedChangeListener { button, isChecked ->
        button.setText(
            if (isChecked) R.string.action_auto_install else R.string.action_manual_install
        )
        sdkVersionLayout.isEnabled = isChecked
        jdkVersionLayout.isEnabled = isChecked
        ndkVersionLayout.isEnabled = isChecked
        installGit.isEnabled = isChecked
        installOpenssh.isEnabled = isChecked
      }

      val sdkVersions = SdkVersion.entries.map { "SDK ${it.version}" }.reversed()
      sdkVersion.setText(sdkVersions[0])
      sdkVersion.setAdapter(
          ArrayAdapter(
              requireContext(),
              com.google.android.material.R.layout.m3_auto_complete_simple_item,
              sdkVersions,
          )
      )

      val jdkVersions = JdkVersion.entries.map { "JDK ${it.version}" }
      jdkVersion.setText(jdkVersions[0])
      jdkVersion.setAdapter(
          ArrayAdapter(
              requireContext(),
              com.google.android.material.R.layout.m3_auto_complete_simple_item,
              jdkVersions,
          )
      )

      val ndkVersions =
          NdkVersion.entries.map { if (it.version == "0") "Skip" else "NDK ${it.version}" }
      ndkVersion.setText(ndkVersions[0])
      ndkVersion.setAdapter(
          ArrayAdapter(
              requireContext(),
              com.google.android.material.R.layout.m3_auto_complete_simple_item,
              ndkVersions,
          )
      )
    }

    updateConnectionStatus()
  }

  fun isSkipMode(): Boolean = _content?.modeSkip?.isChecked == true
  @Volatile
  private var isExtractingNdk: Boolean = false

  fun isOfflineNdkOnly(): Boolean = _content?.modeOfflineOnly?.isChecked == true
  fun isGradleOnly(): Boolean = _content?.modeGradleOnly?.isChecked == true
  fun isBothModes(): Boolean = _content?.modeBoth?.isChecked == true

  fun isNdkInstalled(): Boolean {
    val ndkDir = File(Environment.HOME, "android-sdk/ndk")
    val versions = try {
      SafeNdkDeleter(ndkDir).getInstalledVersions()
    } catch (_: Throwable) {
      emptyList()
    }
    val prefManager = BaseApplication.getBaseInstance().prefManager
    val hasDiskNdk = versions.isNotEmpty() || (ndkDir.exists() && ndkDir.isDirectory && ndkDir.listFiles()?.any { SafeNdkDeleter.isValidNdkDir(it) } == true)
    return hasDiskNdk || (prefManager.getBoolean("ndk_installed", false) && ndkDir.exists())
  }

  fun updateNdkStatus() {
    val currentContent = _content ?: return
    val ndkDir = File(Environment.HOME, "android-sdk/ndk")
    val versions = try {
      SafeNdkDeleter(ndkDir).getInstalledVersions()
    } catch (_: Throwable) {
      emptyList()
    }
    val prefManager = BaseApplication.getBaseInstance().prefManager
    val activeVer = try {
      IBuildSystemUtils.getNdkVersion() ?: prefManager.getString("bs_native_kit_version", null)
    } catch (_: Throwable) {
      prefManager.getString("bs_native_kit_version", null)
    } ?: versions.firstOrNull()

    if (versions.isNotEmpty() || prefManager.getBoolean("ndk_installed", false)) {
      val displayVer = activeVer ?: versions.firstOrNull() ?: "Installed"
      currentContent.setupNdkStatusText.text = "✅ NDK Installed: $displayVer"
      currentContent.setupNdkStatusText.setTextColor(android.graphics.Color.parseColor("#22C55E"))
      currentContent.btnInstallNdk.text = "📦 Re-import / Update Offline NDK Archive"
    } else {
      currentContent.setupNdkStatusText.text = "❌ NDK Not Installed. Please install an offline NDK archive to continue."
      currentContent.setupNdkStatusText.setTextColor(android.graphics.Color.parseColor("#EF4444"))
      currentContent.btnInstallNdk.text = "📦 Select & Install Offline NDK Archive"
    }
  }

  private fun installNdkArchiveFromUri(uri: Uri) {
    val currentContent = _content ?: return
    currentContent.setupNdkProgressBar.isVisible = true
    currentContent.setupNdkProgressText.isVisible = true
    currentContent.btnInstallNdk.isEnabled = false
    currentContent.setupNdkProgressText.text = "Importing NDK archive..."
    isExtractingNdk = true

    val appContext = requireContext().applicationContext
    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
      val ndkDir = File(Environment.HOME, "android-sdk/ndk")
      val importer = NdkArchiveImporter()
      val result = try {
        importer.importFromUri(
            context = appContext,
            uri = uri,
            targetBaseDir = ndkDir,
            onProgress = { progressMsg ->
              runOnUiThread {
                _content?.setupNdkProgressText?.text = progressMsg
              }
            }
        )
      } finally {
        isExtractingNdk = false
      }

      withContext(Dispatchers.Main) {
        if (_content == null) return@withContext
        _content?.setupNdkProgressBar?.isVisible = false
        _content?.setupNdkProgressText?.isVisible = false
        _content?.btnInstallNdk?.isEnabled = true

        if (result.success && result.installedDir != null) {
          val prefManager = BaseApplication.getBaseInstance().prefManager
          prefManager.putBoolean("ndk_installed", true)
          IBuildSystemUtils.setNdkVersion(result.installedDir.name)
          prefManager.putString("bs_native_kit_version", result.installedDir.name)
          updateNdkStatus()
          flashSuccess("NDK installed successfully: ${result.installedDir.name}")
        } else {
          _content?.setupNdkStatusText?.text = "❌ Installation failed: ${result.errorMessage ?: "Unknown error"}"
          _content?.setupNdkStatusText?.setTextColor(android.graphics.Color.parseColor("#EF4444"))
          flashError("NDK installation failed: ${result.errorMessage}")
        }
      }
    }
  }

  fun isAutoInstall(): Boolean = content.autoInstallSwitch.isChecked

  fun buildIdeSetupArguments(): Array<String> {
    val args = mutableListOf<String>()
    args.setArgument(IdeSetupArgument.INSTALL_DIR, Environment.HOME.absolutePath)
    args.setArgument(
        IdeSetupArgument.SDK_VERSION,
        SdkVersion.fromDisplayName(content.sdkVersion.text).version,
    )
    args.setArgument(
        IdeSetupArgument.JDK_VERSION,
        JdkVersion.fromDisplayName(content.jdkVersion.text).version,
    )
    val ndkArg = if (isGradleOnly() || isBothModes()) "0" else NdkVersion.fromDisplayName(content.ndkVersion.text).version
    args.setArgument(
        IdeSetupArgument.NDK_VERSION,
        ndkArg,
    )
    args.setArgument(IdeSetupArgument.ASSUME_YES)
    if (content.installGit.isChecked) {
      args.setArgument(IdeSetupArgument.WITH_GIT)
    }
    if (content.installOpenssh.isChecked) {
      args.setArgument(IdeSetupArgument.WITH_OPENSSH)
    }
    return args.toTypedArray()
  }

  private fun MutableList<String>.setArgument(argument: IdeSetupArgument, value: Any? = null) {
    val strVal = value?.toString() ?: ""
    if (argument.requiresValue && strVal.isBlank()) {
      throw IllegalArgumentException("${argument.name} requires a value")
    }

    add(argument.argumentName)
    add(strVal)
  }

  override fun onStart() {
    super.onStart()
    updateConnectionStatus()
    monitorNetworkState()
  }

  override fun onStop() {
    super.onStop()
    removeNetworkMonitors()
  }

  private fun updateConnectionStatus(networkCapabilities: NetworkCapabilities? = null) =
      updateConnectionStatus(getConnectionInfo(requireContext(), networkCapabilities))

  private fun updateConnectionStatus(connectionInfo: ConnectionInfo) = runOnUiThread {
    content.noConnection.root.isVisible = false
    content.cellularConnection.root.isVisible = false
    content.meteredConnection.root.isVisible = false
    content.backgroundDataRestricted.root.isVisible = false

    if (connectionInfo === ConnectionInfo.UNKNOWN || !connectionInfo.isConnected) {
      showNoConnectionWarning()
      return@runOnUiThread
    }

    if (connectionInfo.isCellularTransport) {
      addCellularTransportWarning()
    }

    if (connectionInfo.isMeteredConnection && !connectionInfo.isCellularTransport) {
      addMeteredConnectionWarning()
    }

    if (connectionInfo.isBackgroundDataRestricted) {
      addBackgroundDataRestrictedWarning()
    }
  }

  private fun addBackgroundDataRestrictedWarning() {
    content.backgroundDataRestricted.root.apply {
      setText(R.string.msg_disable_background_data_restriction)
      isVisible = true
    }
  }

  private fun addMeteredConnectionWarning() {
    content.meteredConnection.root.apply {
      setText(R.string.msg_connected_to_metered_connection)
      isVisible = true
    }
  }

  private fun addCellularTransportWarning() {
    content.cellularConnection.root.apply {
      setText(R.string.msg_connected_to_cellular)
      isVisible = true
    }
  }

  private fun showNoConnectionWarning() {
    val msg = SpannableStringBuilder(getString(R.string.msg_no_internet))
    msg.append(" ")
    msg.append(
        getString(R.string.action_open_settings),
        URLSpan(""),
        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
    )

    content.noConnection.root.apply {
      isVisible = true
      setOnClickListener { it.context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    backgroundDataRestrictionReceiver = null
    networkStateChangeCallback = null
  }

  override val isPolicyRespected: Boolean
    get() {
      if (isExtractingNdk) return false
      if (isSkipMode()) return true
      if (isOfflineNdkOnly()) {
        return isNdkInstalled()
      }
      if (isBothModes()) {
        return getConnectionInfo(requireContext()).isConnected && isNdkInstalled()
      }
      return getConnectionInfo(requireContext()).isConnected
    }

  override fun onUserIllegallyRequestedNextPage() {
    if (isExtractingNdk) {
      flashError("NDK extraction in progress. Please wait until extraction completes.")
      return
    }
    if (isSkipMode()) return
    val isConnected = getConnectionInfo(requireContext()).isConnected
    if (isOfflineNdkOnly()) {
      if (!isNdkInstalled()) {
        flashError("Please select and install an offline NDK archive to continue.")
      }
      return
    }
    if (isBothModes()) {
      if (!isConnected) {
        flashError(string.msg_no_internet)
      } else if (!isNdkInstalled()) {
        flashError("Please select and install an offline NDK archive to proceed with Both mode.")
      }
      return
    }
    if (!isConnected) {
      flashError(string.msg_no_internet)
    }
  }

  private fun monitorNetworkState() {
    val connectivityManager = requireContext().getSystemService<ConnectivityManager>() ?: return
    networkStateChangeCallback?.also { connectivityManager.registerDefaultNetworkCallback(it) }

    networkStateChangeCallback =
        object : NetworkCallback() {

          override fun onCapabilitiesChanged(
              network: Network,
              networkCapabilities: NetworkCapabilities,
          ) {
            updateConnectionStatus(networkCapabilities)
          }

          override fun onLost(network: Network) {
            updateConnectionStatus(ConnectionInfo.UNKNOWN)
          }
        }

    val networkRequest =
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
    connectivityManager.registerNetworkCallback(networkRequest, networkStateChangeCallback!!)

    backgroundDataRestrictionReceiver?.also {
      try {
        requireContext().unregisterReceiver(it)
      } catch (err: Throwable) {
        /*ignored*/
      }
    }

    backgroundDataRestrictionReceiver =
        object : BroadcastReceiver() {
          override fun onReceive(context: Context?, intent: Intent?) {
            updateConnectionStatus()
          }
        }

    requireContext()
        .registerReceiver(
            backgroundDataRestrictionReceiver!!,
            IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED),
        )
  }

  private fun removeNetworkMonitors() {
    networkStateChangeCallback?.also {
      requireContext().getSystemService<ConnectivityManager>()?.unregisterNetworkCallback(it)
      networkStateChangeCallback = null
    }

    backgroundDataRestrictionReceiver?.also {
      requireContext().unregisterReceiver(it)
      backgroundDataRestrictionReceiver = null
    }
  }
}
