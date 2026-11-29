package com.truedmgdev.deckline.ui.devices

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.DialogScannerBinding
import com.truedmgdev.deckline.ui.ConnectionViewModel
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import dagger.hilt.android.AndroidEntryPoint
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ScannerDialog : DialogFragment() {
    private val model: EnrollmentViewModel by viewModels()
    private val workspace: WorkspaceViewModel by activityViewModels()
    private val connection: ConnectionViewModel by activityViewModels()
    private var binding: DialogScannerBinding? = null
    private var provider: ProcessCameraProvider? = null
    private var executor = Executors.newSingleThreadExecutor()
    private val detected = AtomicBoolean(false)
    private var lastFrame = 0L
    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) startCamera() else binding?.status?.setText(R.string.camera_denied)
        }
    private val networkPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) submit() else binding?.status?.setText(R.string.connection_permission)
        }
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        Dialog(requireContext(), R.style.Theme_Deckline).apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        executor = Executors.newSingleThreadExecutor()
        return DialogScannerBinding.inflate(inflater, container, false).also { binding = it }.root
    }
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = requireNotNull(binding)
        b.allowCamera.setOnClickListener {
            permission(Manifest.permission.CAMERA, R.string.camera_reason) {
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        }
        b.confirm.setOnClickListener {
            val duplicate = model.state.value.duplicate
            if (duplicate ==
                null
            ) {
                confirmNetwork()
            } else {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(
                        R.string.enrollment_replace
                    ).setMessage(getString(R.string.enrollment_duplicate, duplicate.name))
                    .setNegativeButton(
                        R.string.cancel,
                        null
                    ).setPositiveButton(R.string.enrollment_replace) {
                            _,
                            _
                        ->
                        confirmNetwork()
                    }.show()
            }
        }
        b.scanAgain.setOnClickListener {
            model.reset()
            detected.set(false)
            startCamera()
        }
        b.manual.setOnClickListener {
            parentFragmentManager.setFragmentResult("manual-device", Bundle())
            dismiss()
        }
        b.cancelScan.setOnClickListener { dismiss() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { state ->
                    if (state.success != null) {
                        workspace.selectDevice(state.success.id)
                        connection.repository.connect(state.success)
                        parentFragmentManager.setFragmentResult("enrolled-device", Bundle())
                        dismiss()
                        return@collect
                    }
                    if (state.reviewing || state.message != null) provider?.unbindAll()
                    val code = model.code
                    b.preview.isVisible = !state.reviewing && state.message == null
                    b.allowCamera.isVisible =
                        !state.reviewing && state.message == null && !hasCameraPermission()
                    b.confirm.isVisible = state.reviewing
                    b.confirm.isEnabled = !state.busy
                    b.scanAgain.isVisible = state.message != null || state.reviewing
                    b.scanAgain.isEnabled = !state.busy
                    b.manual.isEnabled = !state.busy
                    b.status.text = when {
                        state.message == R.string.enrollment_storage -> getString(
                            state.message,
                            state.recoveryClient.orEmpty()
                        )

                        state.message != null -> getString(state.message)

                        state.busy -> getString(R.string.enrollment_busy)

                        code != null -> getString(
                            R.string.enrollment_review,
                            code.name,
                            code.agentId,
                            code.relay?.let {
                                getString(
                                    R.string.relay_review,
                                    it.endpoint.url,
                                    it.endpoint.route,
                                    code.tlsEndpoint
                                )
                            }
                                ?: code.endpoints.first(),
                            DateFormat.getTimeInstance().format(Date(code.expiresAt))
                        )

                        hasCameraPermission() -> getString(R.string.scan_instruction)

                        else -> getString(R.string.camera_reason)
                    }
                }
            }
        }
    }
    override fun onStart() {
        super.onStart()
        dialog?.window?.let { window ->
            window.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val root = requireNotNull(binding).root
            ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
                val safe = insets.getInsets(
                    WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars()
                )
                val pad = (16 * resources.displayMetrics.density).toInt()
                v.setPadding(pad + safe.left, pad + safe.top, pad + safe.right, pad + safe.bottom)
                insets
            }
            WindowCompat.getInsetsController(window, root).apply {
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (workspace.preferences.value.immersive) {
                    hide(
                        WindowInsetsCompat.Type.systemBars()
                    )
                }
            }
        }
        if (hasCameraPermission() && !model.state.value.reviewing &&
            model.state.value.message == null
        ) {
            startCamera()
        }
    }
    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    private fun permission(name: String, message: Int, launch: () -> Unit) {
        val prefs = requireContext().getSharedPreferences("scanner_permissions", 0)
        val permanent = prefs.getBoolean(name, false) && !shouldShowRequestPermissionRationale(name)
        MaterialAlertDialogBuilder(requireContext()).setTitle(
            if (name ==
                Manifest.permission.CAMERA
            ) {
                R.string.scan_qr
            } else {
                R.string.network_permission_title
            }
        )
            .setMessage(message).setNegativeButton(R.string.cancel, null)
            .setPositiveButton(
                if (permanent) R.string.open_app_settings else R.string.continue_action
            ) {
                    _,
                    _
                ->
                if (permanent) {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:${requireContext().packageName}")
                        )
                    )
                } else {
                    prefs.edit().putBoolean(name, true).apply()
                    launch()
                }
            }.show()
    }
    private fun confirmNetwork() {
        if (model.code?.relay != null || android.os.Build.VERSION.SDK_INT < 37 ||
            connection.repository.permitted()
        ) {
            submit()
        } else {
            permission(
                Manifest.permission.ACCESS_LOCAL_NETWORK,
                R.string.network_permission_reason
            ) {
                networkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
        }
    }
    private fun submit() {
        model.enroll(android.os.Build.MODEL.take(64), reuseConfirmed = true)
    }
    private fun startCamera() {
        if (!hasCameraPermission() || model.state.value.reviewing) return
        detected.set(false)
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            if (binding == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                model.state.value.reviewing
            ) {
                return@addListener
            }
            try {
                provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider =
                        binding?.preview?.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(
                    ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                ).build()
                analysis.setAnalyzer(executor) { frame ->
                    try {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (detected.get() || now - lastFrame < 400) return@setAnalyzer
                        lastFrame = now
                        val plane = frame.planes[0]
                        val source = plane.buffer.duplicate()
                        val bytes = ByteArray(frame.width * frame.height)
                        val base = source.position()
                        for (y in 0 until frame.height) {
                            for (x in 0 until frame.width) {
                                bytes[y * frame.width + x] =
                                    source.get(base + y * plane.rowStride + x * plane.pixelStride)
                            }
                        }
                        var luminance: com.google.zxing.LuminanceSource =
                            PlanarYUVLuminanceSource(
                                bytes,
                                frame.width,
                                frame.height,
                                0,
                                0,
                                frame.width,
                                frame.height,
                                false
                            )
                        val reader = QRCodeReader()
                        for (rotation in 0..3) {
                            val text = runCatching {
                                reader.decode(
                                    BinaryBitmap(HybridBinarizer(luminance)),
                                    mapOf(DecodeHintType.TRY_HARDER to true)
                                ).text
                            }.getOrNull()
                            reader.reset()
                            if (text != null) {
                                if (detected.compareAndSet(false, true)) {
                                    binding?.root?.post {
                                        if (binding !=
                                            null
                                        ) {
                                            model.scan(
                                                text,
                                                workspace.state.value.workspace.devices.find {
                                                    it.id == arguments?.getString("profile")
                                                }
                                            )
                                        }
                                    }
                                }
                                break
                            }
                            luminance = luminance.rotateCounterClockwise()
                        }
                    } catch (
                        _: Exception
                    ) { /* Undecodable camera frame; never persisted or logged. */ } finally {
                        frame.close()
                    }
                }
                provider?.unbindAll()
                provider?.bindToLifecycle(
                    viewLifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
                binding?.status?.setText(R.string.scan_instruction)
            } catch (_: Exception) {
                binding?.status?.setText(R.string.camera_failed)
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }
    override fun onStop() {
        provider?.unbindAll()
        super.onStop()
    }
    override fun onDestroyView() {
        provider?.unbindAll()
        executor.shutdownNow()
        binding = null
        super.onDestroyView()
    }
    override fun onDismiss(dialog: android.content.DialogInterface) {
        if (activity?.isChangingConfigurations != true) model.reset()
        super.onDismiss(dialog)
    }
    companion object {
        fun forProfile(id: String) = ScannerDialog().apply {
            arguments = Bundle().apply { putString("profile", id) }
        }
    }
}
