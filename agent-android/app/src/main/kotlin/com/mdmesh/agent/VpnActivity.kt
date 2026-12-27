package com.mdmesh.agent

import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.graphics.drawable.toDrawable
import com.mdmesh.agent.ui.SystemBars
import com.mdmesh.agent.ui.VpnProfilesView
import com.mdmesh.agent.ui.colorSystemBars
import com.mdmesh.agent.vpn.LocalWireGuardViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class VpnActivity : ComponentActivity() {
    private val model: LocalWireGuardViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (inKiosk()) return
        setContentView(R.layout.activity_vpn)
        val root = findViewById<View>(R.id.vpn_scroll)
        val background = getColor(R.color.mdm_app)
        window.setBackgroundDrawable(background.toDrawable())
        colorSystemBars(background)
        SystemBars.fit(this, root, background)
        val column = findViewById<View>(R.id.vpn_column)
        val maxWidth = resources.getDimensionPixelSize(R.dimen.mdm_content_max_width)
        if (resources.displayMetrics.widthPixels > maxWidth) {
            column.layoutParams = (column.layoutParams as FrameLayout.LayoutParams).apply { width = maxWidth }
        }
        findViewById<View>(R.id.vpn_back).setOnClickListener { finish() }
        val profiles = VpnProfilesView(column) { id, action ->
            if (!inKiosk()) model.change(id, action)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { it?.let(profiles::render) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        inKiosk()
    }

    private fun inKiosk(): Boolean = StatusActivity.inKiosk(this).also { if (it) finish() }
}
