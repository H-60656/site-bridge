package com.nightread.pixiv.ui

data class PageState(
    val key: String,
    val index: Int,
    val offset: Int,
    val tab: Int = 0,
    val query: String = "",
)

object PageStateStack {
    private val stack = ArrayDeque<PageState>()
    private const val LIMIT = 16

    fun push(state: PageState) {
        stack.removeAll { it.key == state.key }
        stack.addLast(state)
        while (stack.size > LIMIT) stack.removeFirst()
    }

    fun pop(key: String): PageState? {
        val index = stack.indexOfLast { it.key == key }
        if (index < 0) return null
        return stack.removeAt(index)
    }
}
