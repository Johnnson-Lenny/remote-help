package com.remotehelp.app.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.remotehelp.app.databinding.ActivityMainBinding

/**
 * 首页：角色选择 + 防诈骗警示。
 * 两代人的入口都在这：父母选"我需要帮助"，子女选"我来帮忙"。
 */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.cardElder.setOnClickListener {
            startActivity(Intent(this, ElderMainActivity::class.java))
        }
        binding.cardHelper.setOnClickListener {
            startActivity(Intent(this, HelperMainActivity::class.java))
        }
    }
}
