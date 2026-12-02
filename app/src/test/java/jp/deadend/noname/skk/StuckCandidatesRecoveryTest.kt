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

    /** 実行中の候補サジェスト検索。 */
    private fun activeSearchJob(): kotlinx.coroutines.Job? {
        val f = SKKEngine::class.java.getDeclaredField("mActiveSearchJob")
        f.isAccessible = true
        return f.get(engine) as kotlinx.coroutines.Job?
    }

    /**
     * 検索コルーチンが最後まで進む（キャンセルされる場合も含む）まで待つ。
     * 検索結果の書き戻しが起きるなら、この間に必ず起きる。
     */
    private fun awaitSearchJob(job: kotlinx.coroutines.Job) {
        val deadline = System.currentTimeMillis() + 5000
        while (!job.isCompleted && System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertTrue("候補検索が完了していない", job.isCompleted)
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

    /**
     * 変換開始後に、変換前に走らせた候補サジェスト検索が完了しても、
     * ▼ の変換候補リストを上書きしないこと。
     */
    @Test
    fun `変換開始後に古い候補サジェストが候補リストを上書きしない`() {
        val fakeDict = object : SKKDictionaryInterface {
            override val mRecMan: jdbm.RecordManager? = null
            override val mBTree: jdbm.btree.BTree<String, String>? = null
            override val mIsASCII: Boolean = false
            override val mMutex = kotlinx.coroutines.sync.Mutex()
            val searched = java.util.concurrent.CountDownLatch(1)

            override suspend fun findKeys(
                    scope: kotlinx.coroutines.CoroutineScope,
                    rawKey: String
            ): List<Pair<String, String>> {
                searched.countDown()
                return listOf("かんじ" to "感じ")
            }

            override fun getCandidates(rawKey: String): List<String>? = null
            override fun close() {}
        }
        engine.reopenDictionaries(listOf(fakeDict))

        engine.changeState(engine.kanjiState)
        engine.mKanjiKey.append("かんじ")
        engine.updateSuggestions("かんじ")
        val searchJob =
                activeSearchJob() ?: throw AssertionError("候補検索が開始されていない")
        assertTrue(fakeDict.searched.await(5, java.util.concurrent.TimeUnit.SECONDS))

        // サジェストのメインスレッド処理が走る前に変換を開始する
        engine.changeState(engine.chooseState)
        setCandidateList(listOf("漢字", "幹事"))
        // 古い検索が最後まで進むのを待つ。書き戻しが起きるならこの間に起きる。
        awaitSearchJob(searchJob)

        assertEquals(
                "古いサジェストが変換候補を上書きしている",
                listOf("漢字", "幹事"),
                candidateList()
        )
    }
}
