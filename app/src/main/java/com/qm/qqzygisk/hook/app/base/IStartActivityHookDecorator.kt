package com.qm.qqzygisk.hook.app.base

import android.content.Intent
import io.github.nightstars1.hookbridge.MethodCall

abstract class IStartActivityHookDecorator: BaseSetting() {
    abstract fun onStartActivityIntent(intent: Intent, method: MethodCall): Boolean
}