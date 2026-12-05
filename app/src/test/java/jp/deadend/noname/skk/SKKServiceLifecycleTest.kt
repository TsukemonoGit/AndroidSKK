package jp.deadend.noname.skk

import androidx.test.core.app.ApplicationProvider
import android.content.Intent
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import jp.deadend.noname.skk.engine.SKKChooseState
import jp.deadend.noname.skk.engine.SKKEngine
import jp.deadend.noname.skk.engine.SKKHiraganaState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * IME サービスのライフサイクルが「落ちないこと」を確認する。
 * onCreate を経由せずに onDestroy が呼ばれても super.onDestroy() まで到達すること、
 * 候補ビューに null が渡されても NPE にならないことを対象にする。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SKKServiceLifecycleTest {

    @Test
    fun testCreateAndDestroy() {
        val controller = Robolectric.buildService(SKKService::class.java).create()
        val service = controller.get()
        assertTrue(SKKService.isRunning())
        // 後始末が例外なく完了し、静的インスタンスが残らないこと。
        controller.destroy()
        assertFalse(SKKService.isRunning())
    }

    @Test
    fun testSetCandidatesViewAcceptsNull() {
        val service = Robolectric.buildService(SKKService::class.java).create().get()
        // フレームワークが候補ビューを隠すときに null を渡す経路。
        service.setCandidatesView(null)
    }

    @Test
    fun testApplicationContextIsAvailable() {
        assertNotNull(ApplicationProvider.getApplicationContext<SKKApplication>())
    }

    @Test
    fun testUninitializedEngineDoesNotCrashLifecycle() {
        val service = Robolectric.buildService(SKKService::class.java).create().get()
        // 辞書オープン失敗で onCreate が早期 return した状態を再現する
        val f = SKKService::class.java.getDeclaredField("mEngine")
        f.isAccessible = true
        f.set(service, null)

        assertTrue(service.engineState is SKKHiraganaState)
        service.onFinishInput()
        service.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))

        val intent = Intent().putExtra(SKKService.KEY_COMMAND, SKKService.COMMAND_CLOSE_USER_DICT)
        service.onStartCommand(intent, 0, 1)
    }

    /**
     * 変換中(▼)にキーボードを閉じて再度開くと、候補リストを失った SKKChooseState が残り、
     * 削除/左右/こもじキーが効かなくなる不具合の再発防止。
     * restarting=true でも復元する変換中テキストが無ければ状態をリセットすること。
     */
    @Test
    fun testRestartingWithoutComposingResetsTransientState() {
        val service = Robolectric.buildService(SKKService::class.java).create().get()
        val engineField = SKKService::class.java.getDeclaredField("mEngine")
        engineField.isAccessible = true
        val engine = engineField.get(service) as SKKEngine

        // キーボードを閉じた後と同じ「候補リストの無い変換中状態」を作る
        engine.changeState(engine.chooseState)
        engine.mKanjiKey.setLength(0)
        engine.mComposingText.setLength(0)
        assertTrue(engine.state is SKKChooseState)

        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        service.onStartInput(info, true)

        // 変換中テキストが無い restarting では通常の仮名状態に戻ること
        assertTrue(engine.state is SKKHiraganaState)
    }
}
