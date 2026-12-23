package com.zx.visit.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.zx.visit.core.AppConfigStore
import com.zx.visit.core.NativeShield
import com.zx.visit.databinding.ActivityChannelGateBinding
import com.zx.visit.engine.PublicCloudSync
import kotlinx.coroutines.launch

class ChannelGateActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChannelGateBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeShield.enforce(applicationContext)

        binding = ActivityChannelGateBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val cfg = AppConfigStore.load(this)
        binding.tvChannelHandle.text = cfg.channelHandle

        playFastIntro()
        lifecycleScope.launch {
            PublicCloudSync.pullPublicCloudAll(applicationContext, force = false)
            binding.tvChannelHandle.text = AppConfigStore.load(this@ChannelGateActivity).channelHandle
        }

        binding.btnJoinChannel.setOnClickListener {
            it.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(70).start()
            }.start()
            val latest = AppConfigStore.load(this)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(latest.channelUrl)))
        }

        binding.btnStart.setOnClickListener {
            it.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(70).start()
                goMainSmooth()
            }.start()
        }
    }

    private fun playFastIntro() {
        binding.gateContainer.alpha = 0f
        binding.gateContainer.translationY = 22f
        binding.glowOrb.alpha = 0f

        binding.glowOrb.animate()
            .alpha(1f)
            .setDuration(300L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        binding.gateContainer.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .start()
    }

    private fun goMainSmooth() {
        binding.gateContainer.animate()
            .alpha(0f)
            .translationY(-16f)
            .setDuration(170L)
            .withEndAction {
                startActivity(Intent(this, MainActivity::class.java))
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
                finish()
            }
            .start()
    }
}
