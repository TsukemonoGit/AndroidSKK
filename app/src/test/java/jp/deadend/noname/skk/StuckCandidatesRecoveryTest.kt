package jp.deadend.noname.skk

import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import jp.deadend.noname.skk.engine.SKKEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ▼（候補選択）状態で候補リストが失われたときに、文字入力はできたまま
 * バックスペースと濁点（小文字キー）だけが黙って効かなくなる問題の回帰テスト。
 *
 * 再現経路の一つ: ▼変換中に記号候補（全角/半角キーの右フリック）を開き、
 * 記号を選ぶと、戻り先の ▼ 状態には候補リストが無い。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StuckCandidatesRecoveryTest {

    /**
     * 確定済みテキストだけを保持する最小の InputConnection。
     * 未確定（composing）は表示用に別に持つ。
     */
    private class FakeInputConnection(editText: EditText) :
            BaseInputConnection(editText, true) {
        val committed = StringBuilder()
        var composing: String = ""

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            committed.append(text)
            composing = ""
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            composing = text.toString()
            return true
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence =
                committed.substring(maxOf(0, committed.length - n))

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0) {
                committed.setLength(maxOf(0, committed.length - beforeLength))
            }
            return true
        }

        override fun getSelectedText(flags: Int): CharSequence? = null

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_DEL) {
                deleteSurroundingText(1, 0)
            }
            return true
        }
    }

    private lateinit var service: SKKService
    private lateinit var engine: SKKEngine
    private lateinit var ic: FakeInputConnection

    @Before
    fun setUp() {
        service = Robolectric.buildService(SKKService::class.java).create().get()
        engine = service.mEngine
        service.onCreateInputView()?.let { service.setInputView(it) }
        ic = FakeInputConnection(EditText(service))
        val f = android.inputmethodservice.InputMethodService::class.java
                .getDeclaredField("mInputConnection")
        f.isAccessible = true
        f.set(service, ic)
        skkPrefs.preferFlick = true
        skkPrefs.useDel = false
        engine.changeState(engine.hiraganaState)
    }

    private fun candidateList(): List<String>? {
        val f = SKKEngine::class.java.getDeclaredField("mCandidateList")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST") return f.get(engine) as List<String>?
    }

    private fun setCandidateList(list: List<String>) {
        val f = SKKEngine::class.java.getDeclaredField("mCandidateList")
        f.isAccessible = true
        f.set(engine, list)
        val k = SKKEngine::class.java.getDeclaredField("mCandidateKanjiKey")
        k.isAccessible = true
        k.set(engine, "かんじ")
    }

    private fun backspace() {
        if (!engine.handleBackspace()) service.pressDel()
    }

    /** ▼変換中に記号候補を開いて記号を選ぶ。 */
    private fun pickSymbolDuringConversion() {
        engine.changeState(engine.chooseState)
        setCandidateList(listOf("漢字", "幹事"))
        engine.symbolCandidates(false)
        engine.pickCandidatesViewManually(0)
    }

    @Test
    fun `候補のない▼状態からでもバックスペースが一文字消す`() {
        pickSymbolDuringConversion()
        engine.processKey('a'.code) // 変換は捨てられ、通常の「あ」が入力できる

        val before = ic.committed.toString()
        assertTrue("文字入力はできているはず: '$before'", before.isNotEmpty())
        backspace()
        assertEquals(
                "バックスペースが効いていない: '$before'",
                before.length - 1,
                ic.committed.length
        )
    }

    @Test
    fun `候補のない▼状態からでも濁点が効く`() {
        pickSymbolDuringConversion()
        engine.processKey('k'.code)
        engine.processKey('a'.code) // 「か」

        val before = ic.committed.toString()
        engine.changeLastChar(SKKEngine.LAST_CONVERSION_DAKUTEN)
        assertNotEquals("濁点が効いていない: '$before'", before, ic.committed.toString())
    }

    @Test
    fun `候補のない▼状態では入力状態に戻る`() {
        pickSymbolDuringConversion()
        engine.processKey('a'.code)
        backspace()
        // 未確定の ▼ に留まらず、通常の入力状態に戻っていること
        assertTrue(
                "state=${engine.state.javaClass.simpleName}",
                engine.state is jp.deadend.noname.skk.engine.SKKHiraganaState
        )
        assertEquals(null, candidateList())
    }
}
