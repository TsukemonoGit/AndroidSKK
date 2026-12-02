package jp.deadend.noname.skk.engine

import android.text.SpannableString
import com.android.volley.toolbox.JsonArrayRequest
import com.android.volley.toolbox.Volley
import java.util.ArrayDeque
import jp.deadend.noname.skk.SKKDictionaryInterface
import jp.deadend.noname.skk.SKKHistoryDictionary
import jp.deadend.noname.skk.SKKService
import jp.deadend.noname.skk.SKKUserDictionary
import jp.deadend.noname.skk.dLog
import jp.deadend.noname.skk.vLog
import jp.deadend.noname.skk.hankaku2zenkaku
import jp.deadend.noname.skk.hiragana2katakana
import jp.deadend.noname.skk.isAlphabet
import jp.deadend.noname.skk.katakana2hiragana
import jp.deadend.noname.skk.processConcatAndMore
import jp.deadend.noname.skk.removeAnnotation
import jp.deadend.noname.skk.skkPrefs
import jp.deadend.noname.skk.zenkaku2hankaku
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONException

class SKKEngine(
        private val mService: SKKService,
        private var mDictList: List<SKKDictionaryInterface>,
        private val mUserDict: SKKUserDictionary,
        private val mASCIIDict: SKKUserDictionary,
        private val mHistoryDict: SKKHistoryDictionary?
) {
    // 状態機械のインスタンス。object のプロセス共有を避けるため、エンジンごとに持つ。
    internal val asciiState = SKKASCIIState()
    internal val abbrevState = SKKAbbrevState()
    internal val chooseState = SKKChooseState()
    internal val emojiState = SKKEmojiState()
    internal val hanKanaState = SKKHanKanaState()
    internal val hiraganaState = SKKHiraganaState()
    internal val kanjiState = SKKKanjiState()
    internal val katakanaState = SKKKatakanaState()
    internal val narrowingState = SKKNarrowingState()
    internal val okuriganaState = SKKOkuriganaState()
    internal val zenkakuState = SKKZenkakuState()

    var state: SKKState = hiraganaState
        private set
    internal var kanaState: SKKState = hiraganaState
    internal var oldState: SKKState = hiraganaState
    private var cameFromFlick: Boolean = skkPrefs.preferFlick

    // 候補のリスト．KanjiStateとAbbrevStateでは補完リスト，ChooseStateでは変換候補リストになる
    private var mCandidateList: List<String>? = null
    private var mCompletionList: List<String>? = null
    private var mCurrentCandidateIndex = 0
    private var mCandidateKanjiKey = ""
    // 候補サジェスト検索用スコープ。SupervisorJobにより子Jobのcancelがスコープ全体に影響しない
    private val mSuggestionsScope = CoroutineScope(SupervisorJob())
    // 現在実行中の検索コルーチン。旧検索をキャンセルして新検索を起動するために保持
    private var mActiveSearchJob: Job? = null
    private var mSuggestionsSuspended: Boolean = false
    // 候補サジェスト検索の世代。状態が変わった後に古い検索結果を書き戻さないために使う
    private var mSuggestionGeneration = 0

    // ひらがなや英単語などの入力途中
    internal val mComposing = StringBuilder()

    // 漢字変換のキー 送りありの場合最後がアルファベット 変換中は不変
    internal val mKanjiKey = StringBuilder()

    // 送りがな 「っ」や「ん」が含まれる場合だけ二文字になる
    internal var mOkurigana = ""

    // 実際に表示されているもの
    internal val mComposingText = StringBuilder()

    // 全角で入力する記号リスト
    private val mZenkakuSeparatorMap =
            mutableMapOf(
                    "-" to "ー",
                    "!" to "！",
                    "?" to "？",
                    "~" to "〜",
                    "[" to "「",
                    "]" to "」",
                    "(" to "（",
                    ")" to "）"
            )
    val isRegistering: Boolean
        get() = !mRegistrationStack.isEmpty()

    // 単語登録のための情報
    private val mRegistrationStack = ArrayDeque<RegistrationInfo>()
    private var kanaStateBeforeRegistration: SKKState = hiraganaState

    private class RegistrationInfo(val key: String, val okurigana: String) {
        val entry = StringBuilder()
    }

    // 再変換のための情報
    private class ConversionInfo(
            val candidate: String,
            val list: List<String>,
            val index: Int,
            val kanjiKey: String,
            val okurigana: String
    )

    private var mLastConversion: ConversionInfo? = null

    internal var isPersonalizedLearning = true

    init {
        setZenkakuPunctuationMarks("en")
    }

    fun reopenDictionaries(dictList: List<SKKDictionaryInterface>) {
        for (dict in mDictList) when (dict) {
            mUserDict -> {
                // ユーザー辞書はプロセス内シングルトン。閉じて開き直すと
                // 編集中のツールの参照が無効になるため、ここでは何もしない。
                // 各操作が commit 済みなので、再読み込みも不要。
                mHistoryDict?.reopen()
            }
            else -> dict.close()
        }
        mDictList = dictList
    }

    fun setZenkakuPunctuationMarks(type: String) {
        when (type) {
            "en" -> {
                mZenkakuSeparatorMap["."] = "．"
                mZenkakuSeparatorMap[","] = "，"
            }
            "jp" -> {
                mZenkakuSeparatorMap["."] = "。"
                mZenkakuSeparatorMap[","] = "、"
            }
            "jp_en" -> {
                mZenkakuSeparatorMap["."] = "。"
                mZenkakuSeparatorMap[","] = "，"
            }
            else -> {
                mZenkakuSeparatorMap["."] = "．"
                mZenkakuSeparatorMap[","] = "，"
            }
        }
    }

    fun closeUserDict() {
        // ユーザー辞書 / ASCII 辞書はプロセス内シングルトン。
        // サービス終了に合わせて閉じたり commit したりすると、同時に開いている
        // 辞書ツールの参照を無効にしたり、メインスレッドを待たせたりする。
        // 各操作が commit 済みなので、ここでは何もしない（プロセス終了時に OS が後始末する）。
        // 履歴辞書も同じ理由で閉じない。
    }

    fun processKey(keyCode: Int) {
        val keyChar = keyCode.toChar()
        val stateName = state.javaClass.simpleName
        val isKanji = state is SKKKanjiState
        val isChoose = state is SKKChooseState
        val msg = "processKey: code=$keyCode char='$keyChar' state=$stateName kanji=$isKanji choose=$isChoose compose='${mComposing.toString()}' kanjiKey='${mKanjiKey.toString()}'"
        vLog("SKKEngine: $msg")
        state.processKey(this, keyCode)
        val newStateName = state.javaClass.simpleName
        vLog("SKKEngine: ->after state=$newStateName compose='${mComposing.toString()}' kanjiKey='${mKanjiKey.toString()}'")
    }

    fun handleKanaKey() = state.handleKanaKey(this)

    fun handleBackKey(): Boolean {
        if (!mRegistrationStack.isEmpty()) {
            mRegistrationStack.removeFirst()
        }

        return when {
            state.isTransient -> {
                reset() // 確定なし
                changeState(kanaState)
                true
            }
            !mRegistrationStack.isEmpty() -> {
                reset()
                true
            }
            else -> false
        }
    }

    fun handleEnter(): Boolean {
        when {
            state is SKKChooseState || state is SKKNarrowingState ->
                    pickCandidate(mCurrentCandidateIndex)
            state is SKKKanjiState || state is SKKOkuriganaState || state is SKKAbbrevState ->
                    changeState(kanaState)
            state is SKKEmojiState -> pickSuggestion(mCurrentCandidateIndex)
            else -> {
                if (mComposing.isEmpty()) {
                    if (!mRegistrationStack.isEmpty()) {
                        registerWord()
                    } else {
                        return false
                    }
                } else {
                    // B6修正: zenkaku2hankaku は null を返す可能性がある
                    val textToCommit = if (state is SKKHanKanaState) {
                        zenkaku2hankaku(mComposing.toString()) ?: mComposing.toString()
                    } else {
                        mComposing
                    }
                    commitTextSKK(textToCommit)
                    mComposing.setLength(0)
                }
            }
        }

        return true
    }

    fun handleBackspace(): Boolean {
        // 候補リストを失った▼／絞り込み状態は、何も起きないまま入力を食べ続ける。
        // 通常の入力状態に戻して、確定済みの文字を削除できるようにする。
        if (isConfirmingStateWithoutCandidates()) {
            changeState(kanaState)
            return false
        }

        when {
            state is SKKNarrowingState || state is SKKChooseState || state is SKKEmojiState -> {
                state.afterBackspace(this)
                return true
            }
        }

        // 変換中のものがない場合
        if (mComposing.isEmpty() && mKanjiKey.isEmpty()) {
            if (state is SKKKanjiState || state is SKKAbbrevState) {
                changeState(kanaState)
                return true
            }
            mRegistrationStack.peekFirst()?.entry.let { firstEntry ->
                if (firstEntry == null) return state.isTransient
                if (firstEntry.isNotEmpty()) {
                    firstEntry.deleteCharAt(firstEntry.lastIndex)
                    setComposingTextSKK("")
                } // else 何もしない
            }
        }

        if (mComposing.isNotEmpty()) {
            mComposing.deleteCharAt(mComposing.lastIndex)
        } else if (mKanjiKey.isNotEmpty()) {
            mKanjiKey.deleteCharAt(mKanjiKey.lastIndex)
        }
        state.afterBackspace(this)

        return true
    }

    fun handleCancel(): Boolean {
        return state.handleCancel(this)
    }

    /**
     * ▼／絞り込み状態なのに候補リストが無い（候補を選べない）状態かどうか。
     *
     * 状態遷移の途中や非同期の候補検索の結果、この組み合わせに陥ることがあり、
     * backspace や濁点が「何も起きないのに消費される」状態になる。
     */
    private fun isConfirmingStateWithoutCandidates(): Boolean =
            (state is SKKChooseState || state is SKKNarrowingState) &&
                    mCandidateList.isNullOrEmpty()

    /**
     * 絵文字／記号候補から戻る先。
     *
     * 記号候補へ入る時点で元の▼の候補は捨てられているので、▼／絞り込みへは戻らず
     * 通常の入力状態へ戻す。候補の無い▼に戻すと入力を抜けられなくなる。
     */
    internal fun stateAfterEmoji(): SKKState =
            when (oldState) {
                is SKKChooseState, is SKKNarrowingState -> kanaState
                else -> oldState
            }

    /**
     * commitTextのラッパー 登録作業中なら登録内容に追加し，表示を更新
     * @param text
     */
    fun commitTextSKK(text: CharSequence) {
        dLog("SKKEngine: commitTextSKK text=$text state=${this::class.simpleName}")
        val ic = mService.currentInputConnection ?: return

        mRegistrationStack.peekFirst()?.entry.let { firstEntry ->
            if (firstEntry == null) {
                ic.commitText(text, 1)
                mComposingText.setLength(0)
                return
            }
            firstEntry.append(text)
            setComposingTextSKK("")
        }
    }

    fun resetOnStartInput() {
        clearPendingConfirmation()
        mComposing.setLength(0)
        mKanjiKey.setLength(0)
        mOkurigana = ""
        mCandidateList = null
        mCandidateKanjiKey = ""
        when {
            state.isTransient -> {
                changeState(kanaState)
                mService.showStatusIcon(state.icon)
            }
            state is SKKASCIIState -> mService.hideStatusIcon()
            else -> mService.showStatusIcon(state.icon)
        }

        // onStartInput()では，WebViewのときsetComposingText("", 1)すると落ちるようなのでやめる
    }

    fun chooseAdjacentSuggestion(isForward: Boolean) {
        val candidateList = mCandidateList ?: return

        if (isForward) {
            mCurrentCandidateIndex++
        } else {
            mCurrentCandidateIndex--
        }

        // 範囲外になったら反対側へ
        if (mCurrentCandidateIndex > candidateList.size - 1) {
            mCurrentCandidateIndex = 0
        } else if (mCurrentCandidateIndex < 0) {
            mCurrentCandidateIndex = candidateList.size - 1
        }

        mService.requestChooseCandidate(mCurrentCandidateIndex)
        mKanjiKey.setLength(0)
        mKanjiKey.append(candidateList[mCurrentCandidateIndex])
        setComposingTextSKK(mKanjiKey)
    }

    fun chooseAdjacentCandidate(isForward: Boolean) {
        val candidateList = mCandidateList ?: return

        if (isForward) {
            mCurrentCandidateIndex++
        } else {
            mCurrentCandidateIndex--
        }

        // 最初の候補より戻ると変換に戻る 最後の候補より進むと登録
        if (mCurrentCandidateIndex > candidateList.size - 1)
                when {
                    state is SKKChooseState -> {
                        registerStart(mKanjiKey.toString())
                        return
                    }
                    state is SKKNarrowingState -> {
                        mCurrentCandidateIndex = 0
                    }
                }
        else if (mCurrentCandidateIndex < 0)
                when {
                    state is SKKChooseState -> {
                        if (mComposing.isEmpty()) {
                            // KANJIモードに戻る
                            if (mOkurigana.isNotEmpty()) {
                                mOkurigana = ""
                                mKanjiKey.deleteCharAt(mKanjiKey.length - 1)
                            }
                            changeState(kanjiState)
                            setComposingTextSKK(mKanjiKey)
                            updateSuggestions(mKanjiKey.toString())
                        } else {
                            mKanjiKey.setLength(0)
                            changeState(abbrevState)
                            setComposingTextSKK(mComposing)
                            updateSuggestions(mComposing.toString())
                        }

                        // invokeOnCompletion による蓄積問題を解消するため、updateSuggestions 内で完結させる
                        return
                    }
                    state is SKKNarrowingState -> {
                        mCurrentCandidateIndex = candidateList.size - 1
                    }
                }

        mService.requestChooseCandidate(mCurrentCandidateIndex)
        setCurrentCandidateToComposing()
    }

    fun pickCandidatesViewManually(index: Int, unregister: Boolean = false) {
        val state = state
        if (state is SKKConfirmingState) {
            state.apply {
                pendingLambda?.let {
                    it.invoke()
                    pendingLambda = null
                    return
                }
            }
        }
        when {
            state is SKKChooseState || state is SKKNarrowingState ->
                    pickCandidate(index, unregister = unregister)
            state is SKKAbbrevState || state is SKKKanjiState || state is SKKASCIIState ||
                    state is SKKEmojiState || state is SKKOkuriganaState ->
                    pickSuggestion(index, unregister)
            // IME は落ちないことを優先する。候補ビューのタップで到達し得る経路なので
            // 例外ではなくログ＋無視にする。
            else -> dLog("cannot pick candidate in $state")
        }
    }

    fun prepareToMushroom(clip: String): String {
        val str =
                when {
                    state is SKKKanjiState || state is SKKAbbrevState -> mKanjiKey.toString()
                    state is SKKASCIIState -> getPrefixASCII().ifEmpty { clip }
                    else -> clip
                }

        if (state.isTransient) {
            changeState(kanaState)
        } else {
            reset()
            mRegistrationStack.clear()
        }

        return str
    }

    // changeLastChar 関数の完全な修正版 rev.2
    // 変更点:
    //   1. state is SKKChooseState ブランチ: mOkurigana.isEmpty() 時に濁点・半濁点を処理
    //   2. 新規条件 isRegistering + entry.isEmpty():
    //      - regInfo.okurigana.isEmpty() のケース: key末尾の仮名を濁音化して送りがなにする
    //      - regInfo.okurigana.isNotEmpty() のケース: 送りがな自体を濁音化し key末尾子音を置換する
    //      （前回: okurigana.isNotEmpty() で return していたため "つなk" 等のケースが未対応だった）

    fun changeLastChar(type: String) {
        // 候補リストを失った▼／絞り込み状態からは入力状態に戻し、確定済みの文字に対して
        // 濁点・小文字変換などを適用する（黙って無視され続けないように）。
        if (isConfirmingStateWithoutCandidates()) changeState(kanaState)

        when {
            state is SKKKanjiState && mComposing.isEmpty() && mKanjiKey.isNotEmpty() -> {
                val s = mKanjiKey.toString() // ▽あい
                val idx = s.length - 1
                if (idx < 1 && type == LAST_CONVERSION_SHIFT) return // ▽あ
                val newLastChar = RomajiConverter.convertLastChar(s.substring(idx), type).second
                // この convertLastChar に 2 文字が渡ることはない

                mKanjiKey.deleteCharAt(idx)
                if (type == LAST_CONVERSION_SHIFT) {
                    mKanjiKey.append(RomajiConverter.getConsonantForVoiced(newLastChar))
                    mOkurigana = newLastChar
                    conversionStart(mKanjiKey) // ▼合い
                } else {
                    mKanjiKey.append(newLastChar)
                    setComposingTextSKK(mKanjiKey)
                    updateSuggestions(mKanjiKey.toString())
                }
            }
            state is SKKNarrowingState &&
                    mComposing.isEmpty() &&
                    narrowingState.mHint.isNotEmpty() -> {
                val hint = narrowingState.mHint // ▼藹 hint: わ
                val idx = hint.length - 1
                if (type == LAST_CONVERSION_SHIFT) return
                val newLastChar = RomajiConverter.convertLastChar(hint.substring(idx), type).second
                // この convertLastChar にも 2 文字が渡ることはない

                hint.deleteCharAt(idx)
                hint.append(newLastChar)
                narrowCandidates(hint.toString())
            }
            state is SKKChooseState -> {
                if (mOkurigana.isEmpty()) {
                    // [修正1] 送りなし変換中に濁点・半濁点ボタンが押された場合:
                    // mKanjiKey 末尾の仮名を送りがなとして濁音化し、変換をやりなおす。
                    if (type != LAST_CONVERSION_DAKUTEN &&
                                    type != LAST_CONVERSION_HANDAKUTEN &&
                                    type != LAST_CONVERSION_SMALL &&
                                    type != LAST_CONVERSION_TRANS
                    )
                            return
                    if (mKanjiKey.isEmpty()) return
                    val lastChar = mKanjiKey.last().toString()

                    // タップ(SMALL)でも濁音化できるように TRANS に振る
                    val effectiveType =
                            if (type == LAST_CONVERSION_SMALL) LAST_CONVERSION_TRANS else type
                    val newOkurigana =
                            RomajiConverter.convertLastChar(lastChar, effectiveType).second

                    if (newOkurigana == lastChar) return // 変換不可（あ行等）
                    mKanjiKey.deleteCharAt(mKanjiKey.length - 1)
                    mKanjiKey.append(RomajiConverter.getConsonantForVoiced(newOkurigana))
                    mOkurigana = newOkurigana
                    conversionStart(mKanjiKey)
                    return
                }
                val okurigana = mOkurigana // ▼合い (okurigana = い)

                // 送りありでもタップで濁音化等を可能にする
                val effectiveType =
                        if (type == LAST_CONVERSION_SMALL) LAST_CONVERSION_TRANS else type
                val newOkurigana = RomajiConverter.convertLastChar(okurigana, effectiveType).second

                if (type == LAST_CONVERSION_SHIFT) {
                    handleCancel() // ▽あ (mOkurigana = null)
                    mKanjiKey.append(newOkurigana) // ▽あい
                    setComposingTextSKK(mKanjiKey)
                    updateSuggestions(mKanjiKey.toString())
                    return
                }
                // 例外: 送りがなが「っ」になる場合は，どのみち必ずt段の音なのでmKanjiKeyはそのまま
                // 「ゃゅょ」で送りがなが始まる場合はないはず
                if (type != LAST_CONVERSION_SMALL) {
                    mKanjiKey.deleteCharAt(mKanjiKey.length - 1)
                    mKanjiKey.append(RomajiConverter.getConsonantForVoiced(newOkurigana))
                } else if (newOkurigana != okurigana) {
                    // タップで濁音化等が起きた場合はキーも更新する
                    mKanjiKey.deleteCharAt(mKanjiKey.length - 1)
                    mKanjiKey.append(RomajiConverter.getConsonantForVoiced(newOkurigana))
                }
                mOkurigana = newOkurigana
                conversionStart(mKanjiKey) // 変換やりなおし
            }
            // [修正2] 辞書登録モードかつエントリが未入力（変換候補なしで自動遷移したケース）での
            // 濁点・半濁点処理: 登録スタックから元キーを復元し、濁音化して変換を再試行する。
            //
            // ケース A: regInfo.okurigana が空（送りなし登録）
            //   例: key="あか", okurigana="" → targetChar="か" → "が", key="あg"
            // ケース B: regInfo.okurigana が非空（送りあり登録で候補なし）
            //   例: key="つなk", okurigana="か" → targetChar="か" → "が", key="つなg"
            //
            // 両ケースとも: key末尾の子音を新しい濁音子音に置き換えて再変換する。
            isRegistering &&
                    mRegistrationStack.peekFirst()?.entry?.isEmpty() == true &&
                    (type == LAST_CONVERSION_DAKUTEN ||
                            type == LAST_CONVERSION_HANDAKUTEN ||
                            type == LAST_CONVERSION_SMALL ||
                            type == LAST_CONVERSION_TRANS) -> {
                val regInfo = mRegistrationStack.peekFirst() ?: return
                val key = regInfo.key
                if (key.isEmpty()) return
                // 送りがな設定済みならそれを濁音化、なければ key 末尾의 仮名を濁音化
                val targetChar =
                        if (regInfo.okurigana.isNotEmpty()) regInfo.okurigana
                        else key.last().toString()

                // タップ(SMALL)でも濁点等を扱えるように TRANS に振る
                val effectiveType =
                        if (type == LAST_CONVERSION_SMALL) LAST_CONVERSION_TRANS else type
                val newOkurigana = RomajiConverter.convertLastChar(targetChar, effectiveType).second
                if (newOkurigana == targetChar) return // 変換不可
                mRegistrationStack.removeFirst()
                mKanjiKey.setLength(0)
                mKanjiKey.append(key.dropLast(1))
                mKanjiKey.append(RomajiConverter.getConsonantForVoiced(newOkurigana))
                mOkurigana = newOkurigana
                conversionStart(mKanjiKey)
            }
            mComposing.isEmpty() && mKanjiKey.isEmpty() -> {
                val ic = mService.currentInputConnection ?: return
                val cs = ic.getTextBeforeCursor(2, 0) ?: return
                // 0〜2 文字を 0〜3 文字にするので注意!
                val newLast2Chars = RomajiConverter.convertLastChar(cs.toString(), type)
                dLog("changeLastChar: 2chars=$newLast2Chars")
                if (newLast2Chars.first.isEmpty() && newLast2Chars.second.isEmpty()) return

                val deleteTwo = (cs.length == 2 && newLast2Chars.first.isEmpty())
                val newLastChar = newLast2Chars.second

                val firstEntry = mRegistrationStack.peekFirst()?.entry
                if (firstEntry != null) {
                    if (firstEntry.isEmpty()) return
                    firstEntry.deleteCharAt(firstEntry.length - 1)
                    if (deleteTwo) {
                        firstEntry.deleteCharAt(firstEntry.length - 2)
                    }
                    if (type == LAST_CONVERSION_SHIFT) {
                        mKanjiKey.append(katakana2hiragana(newLastChar))
                        changeState(kanjiState)
                        setComposingTextSKK(mKanjiKey)
                        updateSuggestions(mKanjiKey.toString())
                    } else {
                        firstEntry.append(newLastChar)
                        setComposingTextSKK("")
                    }
                } else {
                    // 同じ部分を消してまた書くのは避ける
                    when {
                        cs.isEmpty() -> if (type != LAST_CONVERSION_SHIFT) return
                        !deleteTwo -> {
                            if (cs.last() == newLastChar.last() && type != LAST_CONVERSION_SHIFT)
                                    return
                            else ic.deleteSurroundingText(1, 0)
                        }
                        else -> ic.deleteSurroundingText(2, 0)
                    }
                    if (type == LAST_CONVERSION_SHIFT) {
                        mKanjiKey.append(katakana2hiragana(newLastChar))
                        changeState(kanjiState) // Abbrevから来ることはないはず
                        setComposingTextSKK(mKanjiKey)
                        updateSuggestions(mKanjiKey.toString())
                    } else {
                        ic.commitText(
                                if (state is SKKHanKanaState) zenkaku2hankaku(newLastChar)
                                else newLastChar,
                                1
                        )
                        mComposingText.setLength(0)
                    }
                }
            }
        }
    }

    internal fun getZenkakuSeparator(key: String) = mZenkakuSeparatorMap[key]

    /**
     * setComposingTextのラッパー 変換モードマーク等を追加する
     * @param text
     */
    internal fun setComposingTextSKK(text: CharSequence) {
        val ic = mService.currentInputConnection ?: return
        val ct = mComposingText
        ct.setLength(0)

        if (mRegistrationStack.isNotEmpty()) {
            val depth = mRegistrationStack.size
            repeat(depth) { ct.append("[") }
            ct.append("登録")
            repeat(depth) { ct.append("]") }

            mRegistrationStack.peekFirst()?.let { regInfo ->
                val key =
                        if (kanaState is SKKHiraganaState) regInfo.key
                        else hiragana2katakana(regInfo.key)!!
                val okurigana =
                        if (kanaState is SKKHiraganaState) regInfo.okurigana
                        else hiragana2katakana(regInfo.okurigana).orEmpty()
                // 半角カナ変換はあとで
                if (okurigana.isEmpty()) {
                    ct.append(key)
                } else {
                    ct.append(key.dropLast(1))
                    ct.append("*")
                    ct.append(okurigana)
                }
                ct.append("：")
                ct.append(regInfo.entry) // ここはカナ変換しない
            }
        }

        if (skkPrefs.prefixMark) {
            if (!isPersonalizedLearning) {
                ct.append("㊙")
            }
            if (state is SKKAbbrevState || state is SKKKanjiState || state is SKKOkuriganaState
            ) {
                ct.append("▽")
            } else if (state is SKKChooseState || state is SKKNarrowingState) {
                ct.append("▼")
            }
        } else if (text.isEmpty()) {
            ct.append(" ")
        }
        ct.append(
                if (mService.isHiragana) text
                else hiragana2katakana(text.toString(), reversed = true)
        )
        if (state is SKKNarrowingState) {
            ct.append(" hint: ", narrowingState.mHint, mComposing)
        }

        ic.setComposingText(ct, 1)
    }

    /**
     * * 変換スタート 送りありの場合，事前に送りがなをmOkuriganaにセットしておく
     * @param key 辞書のキー 送りありの場合最後はアルファベット
     */
    internal fun conversionStart(key: StringBuilder) {
        if (key.isEmpty()) {
            changeState(kanaState) // ASCIIには戻れない…
            return
        }
        val str = key.toString()

        changeState(chooseState)

        val list =
                findCandidates(str).ifEmpty {
                    findCandidates(str.replace(Regex("\\d+(\\.\\d+)?"), "#")).ifEmpty {
                        return registerStart(str)
                    }
                }

        mCandidateList = list
        mCurrentCandidateIndex = 0
        mCandidateKanjiKey = str
        mService.setCandidates(list, str, skkPrefs.candidatesNormalLines)
        setCurrentCandidateToComposing()
    }

    internal fun narrowCandidates(hint: String) {
        if (narrowingState.mOriginalCandidates == null) {
            narrowingState.mOriginalCandidates = mCandidateList
        }
        val candidates = narrowingState.mOriginalCandidates ?: return

        val narrowed =
                if (hint.isEmpty()) candidates
                else {
                    val hintKanjiSequence =
                            findCandidates(hint).joinToString("") {
                                processConcatAndMore(removeAnnotation(it), "")
                            }

                    // mCandidateKanjiKey("かんじ") -> candidates("漢字", "幹事", "監事", "感じ")
                    // hint("おとこ") -> hintKanjiSequence("男漢♂")
                    candidates
                            .filter { str -> /* str("漢字; 注釈も含む") */
                                str.any { ch ->
                                    hintKanjiSequence.contains(ch)
                                } /* hintKanjiSequenceは注釈なし */ ||
                                        str.contains(hint) /* ひらがなかカタカナでヒントを含むstrもOK */ ||
                                        hiragana2katakana(hint).let {
                                            !it.isNullOrEmpty() && str.contains(it)
                                        }
                            }
                            .let { nList ->
                                if (mCandidateKanjiKey == "emoji")
                                        nList.map { removeAnnotation(it) }
                                else nList
                            }
                }

        if (narrowed.isNotEmpty()) {
            mCandidateList = narrowed
            mCurrentCandidateIndex = 0
            mService.setCandidates(
                    narrowed,
                    mCandidateKanjiKey,
                    if (mCandidateKanjiKey == "emoji") skkPrefs.candidatesEmojiLines
                    else skkPrefs.candidatesNormalLines
            )
        }
        setCurrentCandidateToComposing()
    }

    internal fun reConvert(): Boolean {
        val lastConv = mLastConversion ?: return false

        val s = lastConv.candidate
        dLog("last conversion: $s")
        if (mService.prepareReConversion(s)) {
            mUserDict.rollBack()

            changeState(chooseState)

            mComposing.setLength(0)
            mKanjiKey.setLength(0)
            mKanjiKey.append(lastConv.kanjiKey)
            mOkurigana = lastConv.okurigana
            mCandidateList = lastConv.list
            mCurrentCandidateIndex = lastConv.index
            mCandidateKanjiKey = lastConv.kanjiKey
            mService.setCandidates(
                    mCandidateList,
                    mCandidateKanjiKey,
                    skkPrefs.candidatesNormalLines
            )
            mService.requestChooseCandidate(mCurrentCandidateIndex)
            setCurrentCandidateToComposing()

            return true
        }

        return false
    }

    // 候補サジェスト検索（SupervisorJobベースで直列化・キャンセル制御）
    internal fun updateSuggestions(str: String) {
        if (mSuggestionsSuspended) return

        // 実行中の検索があればキャンセル（SupervisorJobのためスコープは生き続ける）
        mActiveSearchJob?.cancel()
        val generation = ++mSuggestionGeneration

        // 独立したスコープ上で起動。旧検索のキャンセルが新検索に影響しない
        mActiveSearchJob = mSuggestionsScope.launch(Dispatchers.Default) {
            if (isActive.not()) return@launch  // キャンセルされていたら即終了

            val set = mutableSetOf<Pair<String, String>>()

            if (str.isNotEmpty())
                for (dict in mDictList) {
                    addFound(this, set, str, dict)
                }
            str.replace(Regex("\\d+(\\.\\d+)?"), "#").let {
                if (it != str)
                    for (dict in mDictList) {
                        addFound(this, set, it, dict)
                    }
            }

            set.distinctBy { it.second }.let { uniqueSet ->
                // 共有変数への書き込みはメインスレッドで直列化する。さらに世代を確認し、
                // 検索中に状態が変わった（変換を開始した等）場合は結果を書き戻さない。
                withContext(Dispatchers.Main) {
                    if (generation != mSuggestionGeneration) return@withContext
                    // ▼／絞り込みの候補リストは変換候補なので、補完候補で上書きしない
                    if (state is SKKChooseState || state is SKKNarrowingState) {
                        return@withContext
                    }
                    mCompletionList = uniqueSet.map { it.first }
                    mCandidateList = uniqueSet.map { it.second }
                    mCandidateKanjiKey = str
                    mCurrentCandidateIndex = 0
                    if (str == "emoji")
                        mService.setCandidates(
                            mCandidateList?.map { removeAnnotation(it) },
                            str,
                            skkPrefs.candidatesEmojiLines
                        )
                    else
                        mService.setCandidates(
                            mCandidateList,
                            str,
                            skkPrefs.candidatesNormalLines
                        )
                    // 候補決定処理をコルーチン内で完結（invokeOnCompletion 依存を解消）
                    // 後退遷移時（Choose/Abbrev → Kanji に戻る）のみ composing text を更新
                    // 通常のかな入力中（KanjiState/OkuriganaStateなど）は候補表示のみ更新し、
                    // composing text は上書きしない
                    if (state is SKKChooseState || state is SKKAbbrevState) {
                        setCurrentCandidateToComposing()
                    }
                }
            }
        }
    }

    internal fun suspendSuggestions() {
        mActiveSearchJob?.cancel()
        mActiveSearchJob = null
        mSuggestionGeneration++
        mSuggestionsSuspended = true
    }

    internal fun resumeSuggestions() {
        mSuggestionsSuspended = false
    }

    /** スコープおよび検索コルーチンをクリーンアップ */
    fun close() {
        mActiveSearchJob?.cancel()
        mSuggestionsScope.cancel()
    }

    private suspend fun addFound(
            scope: CoroutineScope,
            target: MutableSet<Pair<String, String>>,
            key: String,
            dict: SKKDictionaryInterface
    ) {
        val dictionary =
                when (dict) {
                    mUserDict -> {
                        if (key == "emoji" || state is SKKASCIIState) mASCIIDict else mUserDict
                    }
                    else -> dict
                }
        if (mService.isHiragana) {
            target.addAll(dictionary.findKeys(scope, key))
        } else
                dictionary.findKeys(scope, key).forEach { suggestion ->
                    target.add(
                            suggestion.first to
                                    hiragana2katakana(suggestion.second, reversed = true)!!
                    )
                }
    }

    internal fun updateSuggestionsASCII() {
        if (state !is SKKASCIIState) return
        mSuggestionsScope.launch(Dispatchers.Default) {
            delay(50) // バックスペースなどの処理が間に合っていないことがあるので
            if (isActive) updateSuggestions(getPrefixASCII())
        }
    }

    private fun getPrefixASCII(): String {
        val ic = mService.currentInputConnection ?: return ""
        val tbc = ic.getTextBeforeCursor(ASCII_WORD_MAX_LENGTH, 0) ?: return ""
        return tbc.split(Regex("[^a-zA-Z0-9]")).last()
    }

    private fun deletePrefixASCII(expected: String): Boolean {
        val ic = mService.currentInputConnection ?: return false
        val tbc = ic.getTextBeforeCursor(expected.length, 0) ?: return false
        val wbc = tbc.split(Regex("[^a-zA-Z0-9]")).last()
        return if (expected.startsWith(wbc)) {
            ic.deleteSurroundingText(wbc.length, 0)
            true
        } else false
    }

    private fun deleteSuffixASCII() {
        val ic = mService.currentInputConnection ?: return
        val tac = ic.getTextAfterCursor(ASCII_WORD_MAX_LENGTH, 0) ?: return
        val wac = tac.split(Regex("[^a-zA-Z0-9]")).first()
        ic.deleteSurroundingText(0, wac.length)
    }

    private fun deleteSuffixASCII(expected: String): Boolean {
        val ic = mService.currentInputConnection ?: return false
        val tac = ic.getTextAfterCursor(ASCII_WORD_MAX_LENGTH, 0) ?: return false
        val wac = tac.split(Regex("[^a-zA-Z0-9]")).first()
        return if (expected.startsWith(wac)) {
            ic.deleteSurroundingText(0, wac.length)
            true
        } else false
    }

    private fun registerStart(str: String) {
        mRegistrationStack.addFirst(RegistrationInfo(str, mOkurigana))
        reset()
        kanaStateBeforeRegistration = kanaState
        changeState(hiraganaState) // 辞書にカタカナで登録してしまわないように
    }

    private fun registerWord() {
        val regInfo = mRegistrationStack.removeFirst()
        if (regInfo.entry.isNotEmpty()) {
            android.util.Log.d(
                    "SKKEngine",
                    "registerWord: key=${regInfo.key}, entry=${regInfo.entry}, okurigana=${regInfo.okurigana}"
            )
            val regEntryStr =
                    regInfo.entry.toString().let {
                        // セミコロンとスラッシュのエスケープ (なので登録で注釈を付けることはできない)
                        if (it.contains(';') || it.contains('/')) {
                            "(concat \"${
                        it.replace(";", "\\073")
                            .replace("/", "\\057")
                        //  .replace("#", "\\043") をしてしまうと数値変換が登録できなくなる
                    }\")"
                        } else it
                    }
            // if (isPersonalizedLearning) { のチェックはこの場合しないでおく
            mUserDict.addEntry(regInfo.key, regEntryStr, regInfo.okurigana)
            mHistoryDict?.addHistory(regInfo.key, regEntryStr)
            (regInfo.entry.toString() + regInfo.okurigana).let {
                commitTextSKK(
                        when {
                            kanaStateBeforeRegistration is SKKHiraganaState -> it
                            kanaStateBeforeRegistration is SKKKatakanaState ->
                                    hiragana2katakana(it, reversed = true).orEmpty()
                            kanaStateBeforeRegistration is SKKHanKanaState ->
                                    zenkaku2hankaku(hiragana2katakana(it)).orEmpty()
                            // 登録した内容が半角化できる文字を含んでいる場合は、やりすぎになるが無視
                            else -> {
                                dLog("registration: unexpected kanaState: $kanaStateBeforeRegistration")
                                it
                            }
                        }
                )
            }
        }
        reset()
        if (mRegistrationStack.isNotEmpty()) {
            setComposingTextSKK("")
        } else {
            changeState(kanaStateBeforeRegistration)
        }
    }

    internal fun cancelRegister() {
        changeState(kanaStateBeforeRegistration)
        val regInfo = mRegistrationStack.removeFirst()
        mKanjiKey.setLength(0)
        mKanjiKey.append(regInfo.key)
        mComposing.setLength(0)
        mKanjiKey.lastOrNull()?.let { maybeComposing ->
            if (isAlphabet(maybeComposing.code)) {
                mKanjiKey.deleteCharAt(mKanjiKey.lastIndex)
                if (!skkPrefs.preferFlick) { // Flickでアルファベットがあっても困る
                    mComposing.append(maybeComposing)
                }
            }
        }
        changeState(kanjiState)
        setComposingTextSKK("${mKanjiKey}${mComposing}")
        updateSuggestions(mKanjiKey.toString())
    }

    internal fun googleTransliterate() {
        if (mRegistrationStack.isEmpty()) {
            if (mKanjiKey.isEmpty()) return
        } else {
            // candidate から選択しただけで登録されるので
            val regInfo = mRegistrationStack.removeFirst() ?: return
            mComposing.setLength(0)
            mKanjiKey.setLength(0)
            mKanjiKey.append(regInfo.key)
            mOkurigana = regInfo.okurigana
        }
        dLog("googleTransliterate mKanjiKey=${mKanjiKey} mOkurigana=${mOkurigana}")

        changeState(kanjiState)
        val query =
                if (mKanjiKey.isNotEmpty() && isAlphabet(mKanjiKey.last().code)) {
                    val trimmedKanjiKey = mKanjiKey.substring(0, mKanjiKey.lastIndex)
                    setComposingTextSKK("${trimmedKanjiKey}*${mOkurigana}")
                    "${trimmedKanjiKey}${mOkurigana}"
                } else {
                    setComposingTextSKK(mKanjiKey.toString())
                    mKanjiKey.toString() // たぶん送り仮名は存在しないはず
                }
        val volleyQueue = Volley.newRequestQueue(mService)
        volleyQueue.add(
                JsonArrayRequest(
                        "https://www.google.com/transliterate?langpair=ja-Hira|ja&text=${query},",
                        { response ->
                            dLog(" googleTransliterate response=${response.toString(4)}")
                            val list = mutableListOf<String>()
                            try {
                                val jsonArray = response.getJSONArray(0).getJSONArray(1)
                                if (jsonArray.length() == 0) {
                                    throw JSONException("no array")
                                }
                                var i = 0
                                while (i < jsonArray.length()) {
                                    val item = StringBuilder(jsonArray.get(i).toString())
                                    if (mOkurigana.isNotEmpty() && item.length > mOkurigana.length
                                    ) {
                                        item.deleteRange(
                                                item.length - mOkurigana.length,
                                                item.length
                                        )
                                    } // 本当は合致しているか確認するべきかもしれない
                                    list.add(item.toString())
                                    i++
                                }
                            } catch (e: JSONException) {
                                dLog(" googleTransliterate JSON error: ${e.message}")
                                list.addAll(
                                        arrayListOf(
                                                "(エラー)",
                                                hiragana2katakana(mKanjiKey.toString())
                                                        ?: mKanjiKey.toString()
                                        )
                                )
                            } finally {
                                changeState(chooseState)
                                mCandidateList = list
                                mCurrentCandidateIndex = 0
                                mCandidateKanjiKey = mKanjiKey.toString()
                                mService.setCandidates(
                                        list,
                                        mKanjiKey.toString(),
                                        skkPrefs.candidatesNormalLines
                                )
                                setCurrentCandidateToComposing()
                            }
                        },
                        { e -> dLog(" googleTransliterate API error: ${e.message}") }
                )
        )
    }

    internal fun symbolCandidates(sequential: Boolean) {
        changeState(emojiState)
        emojiState.isSequential = sequential
        val set = mutableSetOf<Pair<String, String>>()
        runBlocking { addFound(this, set, "/きごう", mASCIIDict) }
        mCandidateList =
                set.map { it.second } +
                        "\"#$%&'()=^~¥|@`[{;+*]},<.>\\_←↓↑→“”‘’『』【】！＂＃＄％＆＇（）－＝＾～￥｜＠｀［｛；＋：＊］｝，＜．＞／？＼＿、。"
                                .toCharArray()
                                .map { it.toString() }
        // B6修正: mCandidateList!! → mCandidateList?.map?.orEmpty()
        mCompletionList = mCandidateList?.map { "/きごう" }.orEmpty()
        mCurrentCandidateIndex = 0
        mCandidateKanjiKey = "/きごう"
        mService.setCandidates(mCandidateList, "/きごう", skkPrefs.candidatesNormalLines)
    }

    private fun findCandidates(key: String): List<String> {
        val userEntry = mUserDict.getEntry(key)
        dLog("user dictionary: $key -> ${userEntry?.candidates} with ${userEntry?.okuriganaBlocks}")
        val (userOkList, userRestList) =
                (userEntry?.candidates ?: listOf()).partition { s ->
                    mOkurigana.isEmpty() ||
                            userEntry?.okuriganaBlocks?.any {
                                it.first == katakana2hiragana(hankaku2zenkaku(mOkurigana)) &&
                                        it.second == s
                                // 送り仮名ブロックを直接使って変換するのではなく、この判定にだけ使っている
                                // なので、送り仮名ブロックだけで存在していても無意味である
                            } == true
                }

        val rawList: List<String> =
                mDictList
                        .asSequence()
                        .mapNotNull { dict ->
                            when (dict) {
                                mUserDict -> userOkList
                                else -> dict.getCandidates(key)
                            }
                        }
                        .fold(listOf<String>()) { acc, list -> acc + list }
                        .plus(userRestList) // 送りがなブロックにマッチしない場合も、無ければ最後に追加

        // 注釈をマージする
        val shortList = rawList.distinctBy { removeAnnotation(it) }
        val dupList = rawList.subtract(shortList.toSet()).filter { it.contains(';') }
        val list =
                shortList
                        .map { candidate ->
                            val oldAnnotations = candidate.split(';').drop(1).toMutableSet()
                            val newAnnotations =
                                    dupList
                                            .mapNotNull {
                                                if (removeAnnotation(it) ==
                                                                removeAnnotation(candidate)
                                                ) {
                                                    val newSet =
                                                            it.split(';')
                                                                    .drop(1)
                                                                    .subtract(oldAnnotations)
                                                    oldAnnotations.addAll(newSet)
                                                    newSet.joinToString(";")
                                                } else null
                                            }
                                            .joinToString(";")
                            candidate + if (newAnnotations.isNotEmpty()) ";$newAnnotations" else ""
                        }
                        .toMutableList()

        if (list.isEmpty()) dLog("Dictionary: Can't find Kanji for $key")

        // 変換履歴がある場合、一番最後に選択した順（履歴の先頭から順）にリストの先頭に持っていく
        val historyValue = mHistoryDict?.getHistory(key)
        if (!historyValue.isNullOrEmpty()) {
            val historyList = historyValue.split("/").filter { it.isNotEmpty() }
            val moved = list.toMutableList()
            // historyList は [最新, 2番目, 3番目...] の順
            // リストの先頭から順に「リストに存在すれば前に移動、なければ追加」していく
            // ただし、追加・移動先は順次インデックスを進める (0, 1, 2...)
            var insertPos = 0
            for (hValue in historyList) {
                val hAnnotated = removeAnnotation(hValue)
                val idx = moved.indexOfFirst { removeAnnotation(it) == hAnnotated }
                if (idx >= 0) {
                    if (idx != insertPos) {
                        moved.add(insertPos, moved.removeAt(idx))
                    }
                    insertPos++
                } else {
                    moved.add(insertPos, hValue)
                    insertPos++
                }
            }
            return moved
        }

        return list
    }

    private fun getCandidate(index: Int): String? =
            mCandidateList?.let { list ->
                if (index in list.indices) {
                    processConcatAndMore(removeAnnotation(list[index]), mCandidateKanjiKey)
                } else {
                    null
                }
            }

    fun setCurrentCandidateToComposing() {
        // 候補リストが未初期化 または 空リストの場合は何もしない
        val candidates = mCandidateList ?: return
        if (candidates.isEmpty()) return
        if (mCurrentCandidateIndex < 0 || mCurrentCandidateIndex >= candidates.size) return

        getCandidate(mCurrentCandidateIndex)?.let { candidate ->
            setComposingTextSKK(candidate + mOkurigana)
        }
    }

    internal fun pickCurrentCandidate(backspace: Boolean = false, unregister: Boolean = false) {
        pickCandidate(mCurrentCandidateIndex, backspace, unregister)
    }

    private fun pickCandidate(index: Int, backspace: Boolean = false, unregister: Boolean = false) {
        if (state !is SKKChooseState && state !is SKKNarrowingState && state !is SKKEmojiState)
                return
        if (mCandidateKanjiKey == "emoji") {
            mKanjiKey.setLength(0)
            mKanjiKey.append(mCandidateKanjiKey)
            mCompletionList = mCandidateList?.map { "emoji" }
            pickSuggestion(index, unregister)
            return
        }
        val candidateList = mCandidateList
        if (candidateList.isNullOrEmpty()) {
            // 候補を選べない▼／絞り込み状態に留まると、backspace や Enter が
            // 何も起きないまま消費され続ける。通常の入力状態に戻す。
            if (state is SKKChooseState || state is SKKNarrowingState) {
                changeState(kanaState)
            }
            return
        }
        val candidate = StringBuilder(getCandidate(index) ?: return)

        if (unregister) {
            val confirmingState = state as SKKConfirmingState
            confirmingState.oldComposingText = mComposingText.toString()
            val unannotated = removeAnnotation(candidateList[index])
            val entryString =
                    "/$unannotated/${
                    if (mOkurigana.isNotEmpty()) "[$mOkurigana/$unannotated/]/" else ""
                }"
            setComposingTextSKK("削除? (y/N) $entryString")
            mService.setCandidates(listOf("削除する $entryString"), "", 1)
            confirmingState.pendingLambda = {
                mUserDict.removeEntry(mKanjiKey.toString(), candidateList[index], mOkurigana)
                reset()
                changeState(kanaState)
            }
            return
        }

        // 履歴保存の調査用ログ
        val historyValue = candidateList[index]
        android.util.Log.d(
                "SKKEngine",
                "addHistory: key=${mKanjiKey}, candidate=$historyValue, isPersonalizedLearning=$isPersonalizedLearning"
        )
        mHistoryDict?.addHistory(mKanjiKey.toString(), historyValue)

        if (backspace) {
            if (mOkurigana.isNotEmpty()) mOkurigana = mOkurigana.dropLast(1)
            else candidate.deleteCharAt(candidate.lastIndex)
        }
        val concat = candidate.toString() + mOkurigana
        val text =
                when {
                    kanaState is SKKHiraganaState -> concat
                    kanaState is SKKKatakanaState ->
                            hiragana2katakana(concat, reversed = true).orEmpty()
                    kanaState is SKKHanKanaState ->
                            zenkaku2hankaku(hiragana2katakana(concat)).orEmpty()
                    else -> {
                        dLog("pickCandidate: unexpected kanaState: $kanaState")
                        concat
                    }
                } // カナかなは互換性あるけど半角カナと全角かなは互換性ない感覚があるので reverse しない
        commitTextSKK(text)
        if (mRegistrationStack.isEmpty()) {
            mLastConversion =
                    ConversionInfo(text, candidateList, index, mKanjiKey.toString(), mOkurigana)
        }

        if (state is SKKNarrowingState && narrowingState.isSequential) return
        reset()
        changeState(kanaState)
    }

    private fun pickSuggestion(index: Int, unregister: Boolean = false) {
        var number = Regex("\\d+(\\.\\d+)?").find(mKanjiKey)
        val rawSuggestion = mCandidateList?.get(index) ?: return
        val s =
                rawSuggestion
                        .map { ch ->
                            if (ch != '#' || number == null) ch.toString()
                            else {
                                number.let {
                                    number = it.next()
                                    it.value
                                }
                            }
                        }
                        .joinToString("")
        val c = mCompletionList?.get(index) ?: return

        when {
            state is SKKAbbrevState -> {
                setComposingTextSKK(s)
                mKanjiKey.setLength(0)
                mKanjiKey.append(s)
                conversionStart(mKanjiKey)
            }
            state is SKKKanjiState || state is SKKOkuriganaState -> {
                // B6修正: katakana2hiragana は null を返す可能性がある
                val hira = if (kanaState is SKKHiraganaState) s
                        else katakana2hiragana(s).orEmpty()
                setComposingTextSKK(hira) // 向こうでカタカナにするので
                val li = hira.length - 1
                val last = hira.codePointAt(li)
                if (isAlphabet(last)) {
                    mKanjiKey.setLength(0)
                    mKanjiKey.append(hira.take(li))
                    mComposing.setLength(0)
                    processKey(Character.toUpperCase(last))
                } else {
                    mKanjiKey.setLength(0)
                    mKanjiKey.append(hira)
                    mComposing.setLength(0)
                    conversionStart(mKanjiKey)
                }
            }

            // 絵文字か記号のときだけ Narrowing でここに来る
            state is SKKASCIIState ||
                    state is SKKEmojiState ||
                    state is SKKNarrowingState -> {
                if (isPersonalizedLearning || unregister) {
                    val lambda = {
                        var newEntry = "/160/$s"
                        val key =
                                when {
                                    state is SKKASCIIState -> c
                                    c == "/きごう" -> c
                                    else -> "emoji"
                                }
                        (mASCIIDict
                                        .getEntry(key)
                                        ?.let { entry ->
                                            entry.candidates
                                                    .asSequence() // freq1, val1, freq2, val2
                                                    .zipWithNext() // (freq1, val1), (val1, freq2),
                                                    // (freq2, val2)
                                                    .filterIndexed { i, _ ->
                                                        i % 2 == 0
                                                    } // (freq1, val1), (freq2, val2)
                                                    .mapNotNull {
                                                        if (it.second == s) {
                                                            newEntry =
                                                                    "/${it.first.toInt().coerceAtLeast(160)}/$s"
                                                            null
                                                        } else it
                                                    }
                                                    .fold("/") { str, pair ->
                                                        "$str${pair.first}/${pair.second}/"
                                                    }
                                        }
                                        .orEmpty())
                                .let {
                                    if (unregister) newEntry = ""
                                    dLog("replaceEntry($key, $newEntry$it)")
                                    mASCIIDict.replaceEntry(key, newEntry + it)
                                }
                    }
                    if (unregister) {
                        val confirmingState = state as SKKConfirmingState
                        confirmingState.oldComposingText = mComposingText.toString()
                        val unannotated = removeAnnotation(rawSuggestion)
                        val entryString =
                                "/$unannotated/${
                                if (mOkurigana.isNotEmpty()) "[$mOkurigana/$unannotated/]/" else ""
                            }"
                        setComposingTextSKK("削除? (y/N) $entryString")
                        mService.setCandidates(listOf("削除する $entryString"), "", 1)
                        confirmingState.pendingLambda = {
                            lambda()
                            reset()
                            changeState(stateAfterEmoji())
                        }
                        return
                    } else {
                        lambda()
                    }
                }
                when {
                    state is SKKASCIIState -> {
                        if (deletePrefixASCII(c)) {
                            commitTextSKK(removeAnnotation(s))
                            deleteSuffixASCII()
                            reset()
                        }
                    }
                    state is SKKEmojiState || state is SKKNarrowingState -> {
                        commitTextSKK(removeAnnotation(s))
                        if (emojiState.isSequential) return
                        reset() // 暗黙の確定がされないように
                        changeState(stateAfterEmoji())
                    }
                }
            }
        }
    }

    private fun reset() {
        // 状態が変わったら、実行中／完了待ちの候補検索結果は書き戻さない
        mActiveSearchJob?.cancel()
        mSuggestionGeneration++
        clearPendingConfirmation()
        mComposing.setLength(0)
        mKanjiKey.setLength(0)
        mOkurigana = ""
        mCandidateList = null
        mCandidateKanjiKey = ""
        mService.clearCandidatesView()
        // currentInputConnection はプラットフォーム型で null 安全が効かない。
        // onFinishInput() 直後などは null になり得るので、無い場合は何もしない。
        val ic = mService.currentInputConnection
        if (ic != null && ic.getSelectedText(0).isNullOrEmpty()) {
            ic.setComposingText(SpannableString(""), 1)
            // SpannableStringしないと BaseInputConnection の replaceTextInternal() で
            // SpannableStringBuilder SPAN_EXCLUSIVE_EXCLUSIVE spans cannot have a zero length
            // というエラーを出してしまう
        }
        mComposingText.setLength(0)
    }

    /**
     * 確認待ち（「削除? (y/N)」）は入力欄をまたいで残してはいけない。
     * 状態はエンジンのインスタンスが持つので、セッション開始・確定時に必ず捨てる。
     */
    private fun clearPendingConfirmation() {
        listOf(
                chooseState,
                emojiState,
                kanjiState,
                narrowingState,
                okuriganaState,
        ).forEach { state ->
            state.pendingLambda = null
            state.oldComposingText = ""
        }
    }

    internal fun changeInputMode(keyCode: Int): Boolean {
        // 入力モード変更操作．変更したらtrue
        when (keyCode) {
            'q'.code -> {
                changeState(
                        if (kanaState is SKKHiraganaState) katakanaState else hiraganaState
                )
                return true
            }
            17 /* Ctrl-Q */ -> {
                changeState(hanKanaState)
                return true
            }
            'l'.code -> {
                if (mComposing.length != 1 || mComposing[0] != 'z') {
                    if (state is SKKKanjiState) {
                        changeState(abbrevState)
                    } else {
                        changeState(asciiState, true)
                    }
                    return true
                }
            } // 「→」を入力するための例外
            'L'.code -> {
                changeState(zenkakuState)
                return true
            }
            '/'.code ->
                    if (mComposing.isEmpty()) {
                        changeState(abbrevState)
                        return true
                    }
        }

        return false
    }

    internal fun commitComposing() {
        if (mKanjiKey.isNotEmpty()) {
            if (!isAlphabet(mKanjiKey.first().code) && isAlphabet(mKanjiKey.last().code)) {
                mKanjiKey.deleteCharAt(mKanjiKey.lastIndex)
            }
            commitTextSKK(
                    when {
                        kanaState is SKKKatakanaState -> hiragana2katakana(mKanjiKey.toString()).orEmpty()
                        kanaState is SKKHanKanaState ->
                                zenkaku2hankaku(hiragana2katakana(mKanjiKey.toString())).orEmpty()
                        else -> mKanjiKey.toString()
                    }
            )
        }
        if (mComposing.toString() == "n") {
            commitTextSKK(
                    when {
                        kanaState is SKKKatakanaState -> "ン"
                        kanaState is SKKHanKanaState -> "ﾝ"
                        else -> "ん"
                    }
            )
        }
        reset()
    }

    internal fun changeState(state: SKKState, force: Boolean = false) {
        val willBeTemporaryView = state is SKKAbbrevState || state is SKKZenkakuState
        val wasTemporaryView = mService.isTemporaryView
        val inCompatibleStates =
                ((this.state is SKKAbbrevState || this.state is SKKKanjiState) &&
                        (state is SKKAbbrevState || state is SKKKanjiState))

        if (this.state !is SKKEmojiState) oldState = this.state
        else mKanjiKey.setLength(0) // mKanjiKey=="emoji"は基本的に無意味なので

        this.state = state

        val prevInputView = if (cameFromFlick) kanaState else asciiState
        if (!state.isTransient || force || willBeTemporaryView || wasTemporaryView) {
            if (!state.isTransient) {
                commitComposing() // 暗黙の確定
            } else if (!inCompatibleStates) {
                reset()
            }
            when {
                force || willBeTemporaryView -> changeSoftKeyboard(state)
                wasTemporaryView ->
                        mService.changeSoftKeyboard(prevInputView) // cameFromFlick に記録しない
            }
            if (mRegistrationStack.isNotEmpty()) setComposingTextSKK("")
            // reset()で一旦消してるので， 登録中はここまで来てからComposingText復活
        }

        when {
            state is SKKHiraganaState || state is SKKKatakanaState || state is SKKHanKanaState ->
                    mService.kanaState = state
            state is SKKNarrowingState -> {
                narrowingState.mHint.setLength(0)
                narrowingState.mOriginalCandidates = null
                narrowingState.mSpaceUsed = false
                narrowingState.isSequential = false
                setCurrentCandidateToComposing()
            }
        }
        if (state.icon != 0) {
            mService.showStatusIcon(state.icon)
        } else if (state is SKKASCIIState) {
            mService.hideStatusIcon()
        }
    }

    private fun changeSoftKeyboard(state: SKKState) {
        // 仮名からASCII以外の一時的なキーボードになるときや明示的変更のとき記録して後で戻れるようにしておく
        when {
            state is SKKAbbrevState || state is SKKZenkakuState ->
                    cameFromFlick = mService.isFlickWidth
            state is SKKASCIIState -> cameFromFlick = false
            state is SKKHiraganaState || state is SKKKatakanaState ||
                    state is SKKHanKanaState -> cameFromFlick = true
            state is SKKEmojiState -> return
        }
        mService.changeSoftKeyboard(state)
    }

    companion object {
        const val LAST_CONVERSION_SMALL = "small"
        const val LAST_CONVERSION_DAKUTEN = "dakuten"
        const val LAST_CONVERSION_HANDAKUTEN = "handakuten"
        const val LAST_CONVERSION_TRANS = "trans"
        const val LAST_CONVERSION_SHIFT = "shift"
        const val ASCII_WORD_MAX_LENGTH = 32
    }
}
