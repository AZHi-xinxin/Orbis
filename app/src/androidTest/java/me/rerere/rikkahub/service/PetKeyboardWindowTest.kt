package me.rerere.rikkahub.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.orbis.character.DragPose
import me.rerere.rikkahub.data.orbis.character.FloatingPetConfig
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Disposable emulator fixture. The input window and floating pet are independent. */
@RunWith(AndroidJUnit4::class)
class PetKeyboardWindowTest {
    @Test fun overlayFollowsKeyboardAndRestoresAfterManualMove() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ui = inst.uiAutomation
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        check(shell("getprop ro.kernel.qemu") == "1")
        val context = inst.targetContext
        check(Settings.canDrawOverlays(context))
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val dir = File(context.filesDir, "pet-test").apply { mkdirs() }
        val sprites = DragPose.entries.associateWith { pose ->
            BitmapFactory.decodeFile(File(dir, pose.tag + ".png").path)
                ?: Bitmap.createBitmap(24,24,Bitmap.Config.ARGB_8888).apply { eraseColor(0xff1265fc.toInt() + pose.ordinal * 4096) }
        }
        val size = (124 * context.resources.displayMetrics.density).toInt()
        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        fun params(w: Int, h: Int, extra: Int) = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags or extra, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; if (android.os.Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0) }
        lateinit var edit: EditText
        lateinit var root: LinearLayout
        lateinit var sprite: ImageView
        lateinit var bubble: View
        lateinit var menu: View
        lateinit var stage: PetStageHost
        val layout = params(-2, -2, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        fun capture(name: String) {
            SystemClock.sleep(450)
            val bmp = requireNotNull(ui.takeScreenshot())
            File(dir,"test-$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG,100,it) }
            bmp.recycle()
        }
        fun onMain(act: () -> Unit) = inst.runOnMainSync { act() }
        fun waitFor(test: () -> Boolean): Boolean {
            repeat(55) {
                var ok = false
                onMain { ok = test() }
                if (ok) return true
                SystemClock.sleep(90)
            }
            return false
        }
        fun move(x: Int, y: Int) = onMain {
            stage.take()
            stage.move(x, y, 20f, 30f)
            stage.release(false)
        }
        onMain {
            edit = EditText(context).apply { hint = "Window test" }
            wm.addView(edit, params(size * 2, size / 2, 0).apply {
                y = size / 2
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            })
            sprite = ImageView(context)
            bubble = View(context).apply { visibility = View.GONE; setBackgroundColor(0xffede1d4.toInt()) }
            menu = View(context).apply { visibility = View.GONE; setBackgroundColor(0xff564656.toInt()) }
            root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(bubble, size * 3 / 2, size / 3)
                addView(sprite, size, size)
                addView(menu, size * 2, size / 3)
            }
            wm.addView(root, layout)
            stage = PetStageHost(root, sprite, layout, wm, sprites, sprites.getValue(DragPose.STAND),
                FloatingPetConfig(normalizedX = .56f, normalizedY = .86f), bubble, menu)
            stage.start()
        }
        try {
            assertTrue(waitFor { edit.hasWindowFocus() })
            onMain { edit.requestFocus() }
            SystemClock.sleep(850)
            fun yOf(view: View) = IntArray(2).also { view.getLocationOnScreen(it) }[1]
            val old = layout.y
            assertTrue("Initial screen position matches stored location",waitFor { old > size && yOf(sprite) == old })
            capture("idle")
            fun open() = onMain { imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT) }
            fun hide() = onMain { imm.hideSoftInputFromWindow(edit.windowToken, 0) }
            open()
            val saw = waitFor { stage.resting && layout.y < old }
            SystemClock.sleep(750)
            capture("up")
            assertTrue("Keyboard was not detected. old=$old now=${layout.y}", saw)
            val perchedY = yOf(sprite)
            onMain { menu.visibility = View.VISIBLE }
            assertTrue("menu sits over the drawing", waitFor {
                menu.height > 0 && yOf(menu) + menu.height <= yOf(sprite) && yOf(sprite) == perchedY
            })
            capture("menu")
            assertTrue("Still resting after opening menu",waitFor { yOf(sprite) == perchedY && yOf(menu) < perchedY })
            onMain { menu.visibility = View.GONE }
            SystemClock.sleep(300)
            hide()
            assertTrue(waitFor { !stage.resting && layout.y == old })
            capture("down")
            open()
            assertTrue(waitFor { stage.resting && layout.y < old })
            SystemClock.sleep(700)
            move(0, size + 60)
            SystemClock.sleep(700)
            capture("left")
            assertTrue(waitFor { !stage.resting && layout.x == 0 && sprite.scaleX == 1f })
            move(100000, size + 60)
            assertTrue(waitFor { !stage.resting && sprite.scaleX == -1f })
            SystemClock.sleep(250)
            capture("right")
            hide()
            SystemClock.sleep(700)
            assertTrue(waitFor { !stage.resting && sprite.scaleX == -1f })
            move(size, 0)
            SystemClock.sleep(350)
            capture("top")
            val topY = layout.y
            val before = yOf(sprite)
            onMain { bubble.visibility = View.VISIBLE }
            assertTrue("bubble is below the hand",waitFor {
                bubble.height > 0 && yOf(bubble) >= yOf(sprite) + size && yOf(sprite) == before
            })
            capture("bubble")
            onMain { bubble.visibility = View.GONE }
            SystemClock.sleep(250)
            assertTrue(waitFor { !stage.resting })
            onMain { wm.removeViewImmediate(edit) }
            val fixture = inst.context.packageName + "/me.rerere.rikkahub.data.orbis.agentwork.PhoneFixtureActivity"
            shell("am start -W -n $fixture --ez dense true")
            val target = android.graphics.Rect()
            val until = SystemClock.elapsedRealtime() + 6500L
            while (SystemClock.elapsedRealtime() < until && target.isEmpty) {
                val active = ui.rootInActiveWindow
                if (active != null && active.packageName?.toString() == inst.context.packageName) {
                    active.findAccessibilityNodeInfosByText("深层输入框").firstOrNull()?.getBoundsInScreen(target)
                }
                SystemClock.sleep(120)
            }
            check(!target.isEmpty) { "External fixture editor did not appear" }
            shell("input tap ${target.centerX()} ${target.centerY()}")
            val externalIme = waitFor { stage.resting && layout.y > topY + size }
            SystemClock.sleep(650)
            capture("other-app")
            assertTrue("Keyboard in other package, pet initially at top", externalIme)
            shell("input keyevent 4")
            assertTrue("Back to top after closing external keyboard", waitFor { !stage.resting && layout.y == topY })
            capture("other-app-closed")
        } finally {
            onMain { stage.close(); wm.removeViewImmediate(root); if (edit.isAttachedToWindow) wm.removeViewImmediate(edit) }
        }
    }
}
