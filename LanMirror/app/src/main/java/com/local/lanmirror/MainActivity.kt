package com.local.lanmirror

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.local.lanmirror.databinding.ActivityMainBinding
import com.local.lanmirror.host.HostActivity
import com.local.lanmirror.viewer.ViewerActivity

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnHostMode.setOnClickListener {
            startActivity(Intent(this, HostActivity::class.java))
        }

        binding.btnViewerMode.setOnClickListener {
            startActivity(Intent(this, ViewerActivity::class.java))
        }
    }
}
