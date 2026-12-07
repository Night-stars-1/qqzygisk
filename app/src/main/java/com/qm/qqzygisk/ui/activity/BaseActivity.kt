package com.qm.qqzygisk.ui.activity

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import com.qm.qqzygisk.R
import io.github.nightstars1.hookbridge.activity.ModuleActivity

abstract class BaseActivity : ComponentActivity(), ModuleActivity {

    override val moduleTheme get() = R.style.Theme_AppDefault

    /** 本次创建是否从已保存状态恢复（旋转或进程恢复）。 */
    protected var createdFromSavedState: Boolean = false
        private set

    override fun getClassLoader() = delegate.getClassLoader()

    override fun onCreate(savedInstanceState: Bundle?) {
        createdFromSavedState = savedInstanceState != null
        delegate.onCreate(savedInstanceState)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        onCreate()
    }

    abstract fun onCreate()

    override fun onConfigurationChanged(newConfig: Configuration) {
        delegate.onConfigurationChanged(newConfig)
        super.onConfigurationChanged(newConfig)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        delegate.onRestoreInstanceState(savedInstanceState)
        super.onRestoreInstanceState(savedInstanceState)
    }
}
