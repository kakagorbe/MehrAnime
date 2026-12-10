package com.example

import android.app.Application
import android.content.Context
import com.example.data.remote.common.AdultProxyBackup
import com.example.data.remote.common.AdultProxyBackupJvmAuthenticator
import com.example.data.remote.common.AdultWorkerManager
import com.example.data.remote.common.DiagLogger

class MehrAnimeApp : Application() {

  // Apply the saved language to the application context as well, so strings
  // read through applicationContext (e.g. the Settings toasts) use the
  // language the user picked, not the system language. See LocaleHelper
  // in MainActivity.kt for why this is done without AppCompatDelegate.
  override fun attachBaseContext(base: Context) {
    super.attachBaseContext(LocaleHelper.wrap(base))
  }

  override fun onCreate() {
    super.onCreate()
    CrashLogger.install(this)
    // 1.0.46: reads the persisted diagnostics flag — the logger is
    // OFF unless the user turned it on in Settings.
    DiagLogger.init(this)
    // Adult traffic via Cloudflare Worker: load the cached worker
    // list, pick one at random, re-read the repo file in background.
    AdultWorkerManager.init(this)
    // Proxy backup for the four Cloudflare-blocked sources: load
    // the cached ZEUS lists + last healthy backup. The private
    // proxy stays first; recovery only runs if it dies.
    AdultProxyBackup.init(this)
    // SOCKS5 login for the proxy chain, if an endpoint carries
    // credentials (no-op otherwise).
    AdultProxyBackupJvmAuthenticator.install()
  }
}
