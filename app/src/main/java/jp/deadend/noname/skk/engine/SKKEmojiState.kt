package jp.deadend.noname.skk.engine

class SKKEmojiState : SKKConfirmingState {
    var isSequential = false
    override val isTransient = false
    override val icon = 0
    override var pendingLambda: (() -> Unit)? = null
    override var oldComposingText = ""

    override fun handleKanaKey(context: SKKEngine) {
        super.handleKanaKey(context)
        context.oldState.handleKanaKey(context)
    }

    override fun processKey(context: SKKEngine, keyCode: Int) {
        if (super.beforeProcessKey(context, keyCode)) return
        when (keyCode) {
            ' '.code -> context.chooseAdjacentSuggestion(true)
            'x'.code -> context.chooseAdjacentSuggestion(false)
            'X'.code -> context.pickCurrentCandidate(unregister = true)
            ':'.code -> {
                context.changeState(context.narrowingState)
                context.narrowingState.isSequential = isSequential
            }

            else -> {
                context.oldState.processKey(context, keyCode)
                if (context.state === context.emojiState) {
                    context.changeState(context.stateAfterEmoji())
                }
            }
        }
    }

    override fun afterBackspace(context: SKKEngine) {
        super.afterBackspace(context)
        context.oldState.afterBackspace(context)
        context.changeState(context.stateAfterEmoji())
    }

    override fun handleCancel(context: SKKEngine): Boolean {
        super.handleCancel(context)
        val ret = context.oldState.handleCancel(context)
        context.changeState(context.stateAfterEmoji())
        return ret
    }

    override fun changeToFlick(context: SKKEngine): Boolean {
        val next = context.stateAfterEmoji()
        context.changeState(next)
        return next.changeToFlick(context)
    }
}
