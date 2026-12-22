package com.tuslutelefon.app

import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo

class RetroImeService : InputMethodService() {

    companion object {
        @Volatile
        var instance: RetroImeService? = null

        @Volatile
        var onTypingChanged: ((Boolean) -> Unit)? = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // Mini ekranda hic yer kaplamaz (0 piksel)
    override fun onCreateInputView(): View {
        return View(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0)
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val editable = attribute != null &&
            attribute.inputType != InputType.TYPE_NULL &&
            attribute.packageName != packageName
        onTypingChanged?.invoke(editable)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (info != null && info.packageName != packageName) {
            onTypingChanged?.invoke(true)
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        onTypingChanged?.invoke(false)
    }

    fun commitText(text: String): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.commitText(text, 1)
    }

    fun deleteChar(): Boolean {
        val ic = currentInputConnection ?: return false
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
            return true
        }
        return ic.deleteSurroundingText(1, 0) ||
            (sendKey(KeyEvent.KEYCODE_DEL))
    }

    fun sendEnter(): Boolean {
        val ic = currentInputConnection ?: return false
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        if (action == EditorInfo.IME_ACTION_SEND ||
            action == EditorInfo.IME_ACTION_SEARCH ||
            action == EditorInfo.IME_ACTION_GO ||
            action == EditorInfo.IME_ACTION_DONE
        ) {
            if (ic.performEditorAction(action)) return true
        }
        return sendKey(KeyEvent.KEYCODE_ENTER)
    }

    fun sendKey(keyCode: Int): Boolean {
        val ic = currentInputConnection ?: return false
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return true
    }

    fun hideIme() {
        requestHideSelf(0)
        onTypingChanged?.invoke(false)
    }
}
