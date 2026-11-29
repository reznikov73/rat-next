package ru.ratnext.mobile.agent

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Служба доступности — единственный законный способ приложения вводить касания
 * за другого (docs/agent-mode-android.md §4). Пользователь включает её руками
 * в системных настройках; здесь только точка доступа к `dispatchGesture`.
 *
 * Держим статическую ссылку: сервис живёт в своём процессе и системе решать,
 * когда его создать и уничтожить, а агенту нужен именно текущий экземпляр.
 */
class RatAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "служба доступности подключена")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        Log.i(TAG, "служба доступности отключена")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "RatNext"

        @Volatile
        var instance: RatAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }
}
