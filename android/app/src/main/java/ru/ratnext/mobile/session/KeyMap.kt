package ru.ratnext.mobile.session

import android.view.KeyEvent

/** Соответствие клавиш Android и виртуальных кодов Windows (VK_*). */
object KeyMap {
    const val VK_SHIFT = 0x10
    const val VK_CONTROL = 0x11
    const val VK_MENU = 0x12
    const val VK_DELETE = 0x2E

    private val plain = HashMap<Char, Int>(96)
    private val shifted = HashMap<Char, Int>(48)

    init {
        for (ch in 'a'..'z') plain[ch] = 0x41 + (ch - 'a')
        for (ch in 'A'..'Z') shifted[ch] = 0x41 + (ch - 'A')
        for (ch in '0'..'9') plain[ch] = 0x30 + (ch - '0')
        plain[' '] = 0x20
        plain['\n'] = 0x0D
        plain['\t'] = 0x09

        val base = mapOf(
            '`' to 0xC0,
            '-' to 0xBD,
            '=' to 0xBB,
            '[' to 0xDB,
            ']' to 0xDD,
            '\\' to 0xDC,
            ';' to 0xBA,
            '\'' to 0xDE,
            ',' to 0xBC,
            '.' to 0xBE,
            '/' to 0xBF,
        )
        plain.putAll(base)

        val withShift = mapOf(
            '~' to 0xC0,
            '!' to 0x31,
            '@' to 0x32,
            '#' to 0x33,
            '$' to 0x34,
            '%' to 0x35,
            '^' to 0x36,
            '&' to 0x37,
            '*' to 0x38,
            '(' to 0x39,
            ')' to 0x30,
            '_' to 0xBD,
            '+' to 0xBB,
            '{' to 0xDB,
            '}' to 0xDD,
            '|' to 0xDC,
            ':' to 0xBA,
            '"' to 0xDE,
            '<' to 0xBC,
            '>' to 0xBE,
            '?' to 0xBF,
        )
        shifted.putAll(withShift)
    }

    fun charToVk(ch: Char): Pair<Int, Boolean>? {
        plain[ch]?.let { return it to false }
        shifted[ch]?.let { return it to true }
        return null
    }

    /** Физическая клавиша Android → VK Windows. null — клавишу не пересылаем. */
    fun vkOf(keyCode: Int): Int? = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 0x41 + (keyCode - KeyEvent.KEYCODE_A)
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 0x30 + (keyCode - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0x70 + (keyCode - KeyEvent.KEYCODE_F1)

        KeyEvent.KEYCODE_ENTER -> 0x0D
        KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D
        KeyEvent.KEYCODE_DEL -> 0x08
        KeyEvent.KEYCODE_FORWARD_DEL -> 0x2E
        KeyEvent.KEYCODE_TAB -> 0x09
        KeyEvent.KEYCODE_ESCAPE -> 0x1B
        KeyEvent.KEYCODE_SPACE -> 0x20

        KeyEvent.KEYCODE_DPAD_LEFT -> 0x25
        KeyEvent.KEYCODE_DPAD_UP -> 0x26
        KeyEvent.KEYCODE_DPAD_RIGHT -> 0x27
        KeyEvent.KEYCODE_DPAD_DOWN -> 0x28
        KeyEvent.KEYCODE_MOVE_HOME -> 0x24
        KeyEvent.KEYCODE_MOVE_END -> 0x23
        KeyEvent.KEYCODE_PAGE_UP -> 0x21
        KeyEvent.KEYCODE_PAGE_DOWN -> 0x22

        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> VK_CONTROL
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> VK_SHIFT
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> VK_MENU
        KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> 0x5B

        KeyEvent.KEYCODE_MINUS -> 0xBD
        KeyEvent.KEYCODE_EQUALS -> 0xBB
        KeyEvent.KEYCODE_LEFT_BRACKET -> 0xDB
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 0xDD
        KeyEvent.KEYCODE_BACKSLASH -> 0xDC
        KeyEvent.KEYCODE_SEMICOLON -> 0xBA
        KeyEvent.KEYCODE_APOSTROPHE -> 0xDE
        KeyEvent.KEYCODE_COMMA -> 0xBC
        KeyEvent.KEYCODE_PERIOD -> 0xBE
        KeyEvent.KEYCODE_SLASH -> 0xBF
        KeyEvent.KEYCODE_GRAVE -> 0xC0

        KeyEvent.KEYCODE_NUMPAD_0 -> 0x60
        KeyEvent.KEYCODE_NUMPAD_1 -> 0x61
        KeyEvent.KEYCODE_NUMPAD_2 -> 0x62
        KeyEvent.KEYCODE_NUMPAD_3 -> 0x63
        KeyEvent.KEYCODE_NUMPAD_4 -> 0x64
        KeyEvent.KEYCODE_NUMPAD_5 -> 0x65
        KeyEvent.KEYCODE_NUMPAD_6 -> 0x66
        KeyEvent.KEYCODE_NUMPAD_7 -> 0x67
        KeyEvent.KEYCODE_NUMPAD_8 -> 0x68
        KeyEvent.KEYCODE_NUMPAD_9 -> 0x69
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0x6A
        KeyEvent.KEYCODE_NUMPAD_ADD -> 0x6B
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0x6D
        KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 0x6F
        KeyEvent.KEYCODE_NUMPAD_DOT -> 0x6E

        else -> null
    }
}
