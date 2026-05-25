package com.aruka.aramata.activity

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.aruka.aramata.R

class SplashActivity : AppCompatActivity() {

    private var isReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val splashScreen = installSplashScreen()
            splashScreen.setKeepOnScreenCondition { !isReady }
        }

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        val splashDelay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 800L else 1500L
        Handler(Looper.getMainLooper()).postDelayed(
            { checkFlowAndNavigate() },
            splashDelay
        )
    }

    private fun checkFlowAndNavigate() {
        val sharedPreferences = getSharedPreferences("AramataSettings", MODE_PRIVATE)
        val isFirstTime = sharedPreferences.getBoolean("first_time", true)

        if (isFirstTime) {
            startActivity(Intent(this, WizardActivity::class.java))
        } else {
            if (allPermissionsGranted()) {
                startActivity(Intent(this, MainActivity::class.java))
            } else {
                startActivity(Intent(this, PermissionActivity::class.java))
            }
        }

        isReady = true
        finish()
    }

    private fun allPermissionsGranted(): Boolean {
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        val overlayGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
        val accessibilityGranted = isAccessibilityServiceEnabled()

        return cameraGranted && overlayGranted && accessibilityGranted
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        return try {
            val accessibilityEnabled = Settings.Secure.getInt(
                contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED
            )
            if (accessibilityEnabled != 1) {
                return false
            }

            val enabledServices = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""

            enabledServices.contains("${packageName}/.service.AccessibilityServiceModule") ||
                    enabledServices.contains("AccessibilityServiceModule")
        } catch (e: Exception) {
            false
        }
    }
}

class WizardActivity : AppCompatActivity() {

    private lateinit var viewPager: ViewPager2
    private lateinit var backButton: Button
    private lateinit var nextButton: Button
    private lateinit var pageIndicator: TextView
    private lateinit var sharedPreferences: SharedPreferences

    private var currentPage = 0
    private var totalPages = 2
    private var startFromWelcome = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wizard)

        sharedPreferences = getSharedPreferences("AramataSettings", MODE_PRIVATE)
        startFromWelcome = intent.getBooleanExtra("start_from_welcome", false)

        if (startFromWelcome) {
            currentPage = 0
            totalPages = 1
        }

        initializeViews()
        setupViewPager()
        setupClickListeners()
        updateUI()
    }

    private fun initializeViews() {
        viewPager = findViewById(R.id.viewPager)
        backButton = findViewById(R.id.backButton)
        nextButton = findViewById(R.id.nextButton)
        pageIndicator = findViewById(R.id.pageIndicator)
    }

    private fun setupViewPager() {
        viewPager.adapter = WizardPagerAdapter(this)
        viewPager.isUserInputEnabled = false

        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                currentPage = position
                updateUI()
            }
        })
    }

    private fun setupClickListeners() {
        backButton.setOnClickListener {
            if (currentPage > 0) {
                currentPage--
                viewPager.currentItem = currentPage
            }
        }

        nextButton.setOnClickListener {
            if (currentPage < totalPages - 1) {
                // Maju ke halaman selanjutnya
                currentPage++
                viewPager.currentItem = currentPage
            } else {
                // Di halaman terakhir, cek apakah EULA sudah disetujui
                val eulaAccepted = sharedPreferences.getBoolean("eula_accepted", false)
                if (!eulaAccepted) {
                    showEulaDialog()
                } else {
                    checkRestrictedSettingsOrProceed()
                }
            }
        }
    }

    private fun showEulaDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.eula_title)
            .setMessage(R.string.eula_message)
            .setCancelable(false)
            .setPositiveButton(R.string.eula_accept) { _, _ ->
                sharedPreferences.edit()
                    .putBoolean("eula_accepted", true)
                    .apply()

                checkRestrictedSettingsOrProceed()
            }
            .setNegativeButton(R.string.eula_decline) { _, _ ->
                // Keluar dari aplikasi sepenuhnya jika menolak EULA
                finishAffinity()
            }
            .show()
    }

    private fun checkRestrictedSettingsOrProceed() {
        if (shouldCheckRestrictedSettings()) {
            showRestrictedSettingsDialog()
        } else {
            proceedToNextActivity()
        }
    }

    private fun shouldCheckRestrictedSettings(): Boolean {
        if (isDebuggable()) {
            return false
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return false
        }

        return isAppSideloaded()
    }

    private fun isDebuggable(): Boolean {
        return (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private fun isAppSideloaded(): Boolean {
        return try {
            val installerName = packageManager.getInstallSourceInfo(packageName).installingPackageName
            installerName != "com.android.vending"
        } catch (e: Exception) {
            true
        }
    }

    private fun showRestrictedSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.restricted_settings_title)
            .setMessage(R.string.restricted_settings_message)
            .setCancelable(false)
            .setPositiveButton(R.string.restricted_settings_open) { _, _ ->
                openAppInfoSettings()
            }
            .setNegativeButton(R.string.restricted_settings_skip) { _, _ ->
                proceedToNextActivity()
            }
            .show()
    }

    private fun openAppInfoSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (e: Exception) {
            proceedToNextActivity()
        }
    }

    private fun proceedToNextActivity() {
        saveSettings()
        if (startFromWelcome) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        } else {
            startActivity(Intent(this, PermissionActivity::class.java))
            finish()
        }
    }

    private fun updateUI() {
        pageIndicator.text = getString(R.string.wizard_page_indicator, currentPage + 1, totalPages)

        backButton.isEnabled = currentPage > 0
        backButton.alpha = if (currentPage > 0) 1.0f else 0.5f

        nextButton.text = when {
            startFromWelcome -> getString(R.string.wizard_finish)
            currentPage == totalPages - 1 -> getString(R.string.btn_continue)
            else -> getString(R.string.wizard_next)
        }
    }

    private fun saveSettings() {
        sharedPreferences.edit()
            .putBoolean("wizard_completed", true)
            .putBoolean("first_time", false)
            .apply()
    }

    class WelcomeFragment : Fragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
        ): View {
            return inflater.inflate(R.layout.fragment_welcome, container, false)
        }
    }

    class InstructionsFragment : Fragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
        ): View {
            return inflater.inflate(R.layout.fragment_instructions, container, false)
        }
    }

    private inner class WizardPagerAdapter(activity: WizardActivity) :
        FragmentStateAdapter(activity) {

        override fun getItemCount(): Int = if (startFromWelcome) 1 else 2

        override fun createFragment(position: Int): Fragment {
            return if (startFromWelcome) {
                InstructionsFragment()
            } else {
                when (position) {
                    0 -> WelcomeFragment()
                    1 -> InstructionsFragment()
                    else -> WelcomeFragment()
                }
            }
        }
    }
}

class PermissionActivity : AppCompatActivity() {

    private lateinit var cameraLayout: LinearLayout
    private lateinit var overlayLayout: LinearLayout
    private lateinit var accessibilityLayout: LinearLayout

    private lateinit var cameraStatusIcon: ImageView
    private lateinit var overlayStatusIcon: ImageView
    private lateinit var accessibilityStatusIcon: ImageView

    private lateinit var continueButton: Button

    companion object {
        private const val REQUEST_CAMERA_PERMISSION = 1001
        private const val PACKAGE_NAME = "com.aruka.aramata"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permission)

        initializeViews()
        setupClickListeners()
        updatePermissionStatus()
        updateContinueButton()
    }

    private fun initializeViews() {
        cameraLayout = findViewById(R.id.cameraLayout)
        overlayLayout = findViewById(R.id.overlayLayout)
        accessibilityLayout = findViewById(R.id.accessibilityLayout)

        cameraStatusIcon = findViewById(R.id.cameraStatusIcon)
        overlayStatusIcon = findViewById(R.id.overlayStatusIcon)
        accessibilityStatusIcon = findViewById(R.id.accessibilityStatusIcon)

        continueButton = findViewById(R.id.continueButton)
    }

    private fun setupClickListeners() {
        cameraLayout.setOnClickListener {
            if (!isCameraGranted()) {
                requestCameraPermission()
            }
        }

        overlayLayout.setOnClickListener {
            if (!isOverlayGranted()) {
                requestOverlayPermission()
            }
        }

        accessibilityLayout.setOnClickListener {
            val prefs = getSharedPreferences("AramataSettings", MODE_PRIVATE)
            val disclosureAccepted = prefs.getBoolean("disclosure_accepted", false)

            if (!disclosureAccepted) {
                showAccessibilityDisclosure()
            } else {
                requestAccessibilityPermission()
            }
        }

        continueButton.setOnClickListener {
            if (allPermissionsGranted()) {
                getSharedPreferences("AramataSettings", MODE_PRIVATE)
                    .edit()
                    .putBoolean("wizard_completed", true)
                    .putBoolean("first_time", false)
                    .apply()
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        }
    }

    private fun requestCameraPermission() {
        requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA_PERMISSION)
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$PACKAGE_NAME")
                )
            )
        }
    }

    private fun requestAccessibilityPermission() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun showAccessibilityDisclosure() {
        AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_disclosure_title)
            .setMessage(R.string.accessibility_disclosure_message)
            .setCancelable(false)
            .setPositiveButton(R.string.accessibility_disclosure_confirm) { _, _ ->
                getSharedPreferences("AramataSettings", MODE_PRIVATE)
                    .edit()
                    .putBoolean("disclosure_accepted", true)
                    .apply()

                requestAccessibilityPermission()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun isCameraGranted(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun isOverlayGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
    }

    private fun isAccessibilityGranted(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
        return enabled?.contains(packageName) == true
    }

    private fun updatePermissionStatus() {
        cameraStatusIcon.setImageResource(
            if (isCameraGranted()) R.drawable.ic_check_circle else R.drawable.ic_cross_circle
        )
        cameraLayout.alpha = if (isCameraGranted()) 0.7f else 1f

        overlayStatusIcon.setImageResource(
            if (isOverlayGranted()) R.drawable.ic_check_circle else R.drawable.ic_cross_circle
        )
        overlayLayout.alpha = if (isOverlayGranted()) 0.7f else 1f

        accessibilityStatusIcon.setImageResource(
            if (isAccessibilityGranted()) R.drawable.ic_check_circle else R.drawable.ic_cross_circle
        )
        accessibilityLayout.alpha = if (isAccessibilityGranted()) 0.7f else 1f
    }

    private fun updateContinueButton() {
        val isGranted = allPermissionsGranted()
        continueButton.isEnabled = isGranted

        if (isGranted) {
            // Menghapus tint warna agar tombol kembali menggunakan desain
            // asli (@drawable/main_button_primary_background) dari styles.xml
            continueButton.backgroundTintList = null
        } else {
            // Menimpa warna tombol menjadi abu-abu gelap dari sistem Android
            continueButton.backgroundTintList = ContextCompat.getColorStateList(this, android.R.color.darker_gray)
        }
    }

    private fun allPermissionsGranted(): Boolean {
        return isCameraGranted() && isOverlayGranted() && isAccessibilityGranted()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
        updateContinueButton()
    }
}
