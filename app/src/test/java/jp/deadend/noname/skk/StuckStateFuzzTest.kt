package jp.deadend.noname.skk

import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnection
import android.widget.EditText
import jp.deadend.noname.skk.engine.SKKChooseState
import jp.deadend.noname.skk.engine.SKKEngine
import jp.deadend.noname.skk.engine.SKKNarrowingState
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/**
 * 濁点（小文字キー）と一文字削除が同時に効かなくなる状態を探すための調査用テスト。
 * 無効な状態の組み合わせが現れたら操作列を出力して失敗する。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StuckStateFuzzTest {

    private lateinit var service: SKKService
    private lateinit var engine: SKKEngine
    private lateinit var editText: EditText
    private lateinit var ic: InputConnection

    private fun setUpEditor() {
        service = Robolectric.buildService(SKKService::class.java).create().get()
        engine = service.mEngine
        service.onCreateInputView()?.let { service.setInputView(it) }
        editText = EditText(service)
        editText.setText("")
        editText.setSelection(0)
        ic = BaseInputConnection(editText, true)
        val f = android.inputmethodservice.InputMethodService::class.java
                .getDeclaredField("mInputConnection")
        f.isAccessible = true
        f.set(service, ic)
        skkPrefs.preferFlick = true
        engine.changeState(engine.hiraganaState)
    }

    private fun candidateList(): List<String>? {
        val f = SKKEngine::class.java.getDeclaredField("mCandidateList")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST") return f.get(engine) as List<String>?
    }

    private fun stateName() = engine.state.javaClass.simpleName

    private fun nativeState(): Boolean =
            engine.state is jp.deadend.noname.skk.engine.SKKHiraganaState ||
                    engine.state is jp.deadend.noname.skk.engine.SKKKatakanaState ||
                    engine.state is jp.deadend.noname.skk.engine.SKKHanKanaState ||
                    engine.state is jp.deadend.noname.skk.engine.SKKASCIIState ||
                    engine.state is jp.deadend.noname.skk.engine.SKKZenkakuState

    private fun describe(op: String): String =
            "$op | state=${stateName()} comp='${engine.mComposing}' kanji='${engine.mKanjiKey}' " +
                    "okuri='${engine.mOkurigana}' candidates=${candidateList()?.size} " +
                    "text='${editText.text}' sel=${editText.selectionStart}"

    /** 無効な内部状態（backspace/濁点が黙って無視される状態）かどうか。 */
    private fun findViolation(): String? {
        if (engine.state is jp.deadend.noname.skk.engine.SKKOkuriganaState &&
                engine.mKanjiKey.isEmpty()) {
            return "okurigana with empty kanjiKey"
        }
        if (nativeState() && engine.mKanjiKey.isNotEmpty()) {
            return "kanjiKey left in non-transient state"
        }
        if ((engine.state is SKKChooseState || engine.state is SKKNarrowingState)) {
            val list = candidateList()
            if (list.isNullOrEmpty()) return "candidate list empty in ${stateName()}"
        }
        return null
    }

    @Test
    fun deterministicTrace() {
        setUpEditor()
        fun dump(op: String) = println("$op -> state=${stateName()} comp='${engine.mComposing}' kanji='${engine.mKanjiKey}' okuri='${engine.mOkurigana}'")
        dump("start")
        for (c in listOf('t', 't', 'X', 'X', 't')) {
            runCatching { engine.processKey(c.code) }.onFailure { println("$c threw ${it}") }
            dump(c.toString())
        }
    }

    @Test
    fun fuzzForStuckBackspaceAndDakuten() {
        val rnd = Random(20261201)
        val operations = mutableListOf<String>()
        var found: String? = null
        var foundTrace: List<String> = emptyList()

        for (trial in 0 until 60) {
            setUpEditor()
            operations.clear()
            repeat(300) { step ->
                if (found != null) return@repeat
                val op = randomOp(rnd)
                operations.add("$op  << before: ${describe(op)}")
                val thrown = runCatching { execute(op) }.exceptionOrNull()
                if (thrown != null) {
                    found = "exception ${thrown.javaClass.simpleName}: ${thrown.message}"
                    foundTrace = operations.toList()
                    return@repeat
                }
                val violation = findViolation()
                if (violation != null) {
                    found = violation
                    foundTrace = operations.toList()
                }
                if (found != null) return@repeat
            }
            if (found != null) break
        }

        if (found != null) {
            println("VIOLATION: $found")
            foundTrace.forEach { println("  $it") }
            throw AssertionError("stuck state: $found\n" + foundTrace.joinToString("\n"))
        }
    }

    private fun randomOp(rnd: Random): String {
        val keys = listOf(
                "k", "a", "s", "i", "t", "u", "n", "h", "e", "o", "m", "y", "r", "w",
                "g", "z", "d", "b", "p", "x", "X", "l", "L", "q", ":", "/", ">",
                "SPACE", "ENTER", "BS", "CANCEL", "KANA", "BACK", "SMALL", "DAKUTEN",
                "HANDAKUTEN", "TRANS", "SHIFT"
        )
        return keys[rnd.nextInt(keys.size)]
    }

    private fun execute(op: String) {
        when (op) {
            "SPACE" -> engine.processKey(' '.code)
            "ENTER" -> engine.handleEnter()
            "BS" -> engine.handleBackspace()
            "CANCEL" -> engine.handleCancel()
            "KANA" -> engine.handleKanaKey()
            "BACK" -> engine.handleBackKey()
            "SMALL" -> engine.changeLastChar(SKKEngine.LAST_CONVERSION_SMALL)
            "DAKUTEN" -> engine.changeLastChar(SKKEngine.LAST_CONVERSION_DAKUTEN)
            "HANDAKUTEN" -> engine.changeLastChar(SKKEngine.LAST_CONVERSION_HANDAKUTEN)
            "TRANS" -> engine.changeLastChar(SKKEngine.LAST_CONVERSION_TRANS)
            "SHIFT" -> engine.changeLastChar(SKKEngine.LAST_CONVERSION_SHIFT)
            else -> op.forEach { engine.processKey(it.code) }
        }
    }
}
