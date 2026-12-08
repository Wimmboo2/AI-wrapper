package dev.wimmboo.omni.ui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import dev.wimmboo.omni.domain.BoundedLruCache

/**
 * Prism Tomorrow syntax highlighting ported natively to Compose AnnotatedString,
 * matching prism-tomorrow.min.css + diff highlighting in index.html.
 */
object CodeHighlighter {
    private val plainColor = Color(0xFFCCCCCC)
    private val commentColor = Color(0xFF999999)
    private val keywordColor = Color(0xFFCC99CD)
    private val stringColor = Color(0xFF7EC699)
    private val numberColor = Color(0xFFF08D49)
    private val functionColor = Color(0xFFF08D49)
    private val typeColor = Color(0xFFF8C555)
    private val operatorColor = Color(0xFF67CDCC)
    private val tagColor = Color(0xFFE2777A)
    private val diffAddFg = Color(0xFF7AAD8A)
    private val diffAddBg = Color(0x267AAD8A)
    private val diffDelFg = Color(0xFFD47878)
    private val diffDelBg = Color(0x26D47878)

    private val plainStyle = SpanStyle(color = plainColor)
    private val commentStyle = SpanStyle(color = commentColor)
    private val keywordStyle = SpanStyle(color = keywordColor)
    private val stringStyle = SpanStyle(color = stringColor)
    private val numberStyle = SpanStyle(color = numberColor)
    private val functionStyle = SpanStyle(color = functionColor)
    private val typeStyle = SpanStyle(color = typeColor)
    private val operatorStyle = SpanStyle(color = operatorColor)
    private val tagStyle = SpanStyle(color = tagColor)
    private val diffAddStyle = SpanStyle(color = diffAddFg, background = diffAddBg)
    private val diffDelStyle = SpanStyle(color = diffDelFg, background = diffDelBg)

    private val HASH_COMMENT_LANGS = hashSetOf(
        "python", "py", "bash", "sh", "shell", "zsh", "yaml", "yml", "ruby", "rb", "toml", "r",
    )
    private val MARKUP_LANGS = hashSetOf("html", "htm", "xml", "svg", "web")

    private val COMMON_KEYWORDS = hashSetOf(
        "fun", "val", "var", "class", "object", "interface", "enum", "sealed", "data", "override",
        "private", "public", "protected", "internal", "companion", "suspend", "inline", "return",
        "if", "else", "when", "for", "while", "do", "try", "catch", "finally", "throw", "import",
        "package", "is", "in", "as", "by", "this", "super", "null", "true", "false",
        "def", "lambda", "async", "await", "yield", "from", "with", "pass", "break", "continue",
        "None", "True", "False", "and", "or", "not", "elif", "except", "raise", "global", "nonlocal",
        "function", "const", "let", "new", "export", "default", "extends", "implements", "typeof",
        "instanceof", "void", "delete", "switch", "case", "undefined", "of", "type", "readonly",
        "fn", "mut", "pub", "struct", "trait", "impl", "match", "mod", "use", "crate", "self", "Self",
        "func", "go", "defer", "chan", "select", "range", "map", "int", "float", "double", "char",
        "bool", "boolean", "string", "static", "final", "abstract", "synchronized", "volatile",
        "SELECT", "FROM", "WHERE", "JOIN", "LEFT", "RIGHT", "INNER", "OUTER", "ON", "GROUP", "BY",
        "ORDER", "LIMIT", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "CREATE", "TABLE",
        "DROP", "ALTER", "AND", "OR", "NOT", "AS", "DISTINCT", "HAVING", "UNION", "NULL",
        "select", "from", "where", "join", "group", "order", "limit", "insert", "update", "delete",
        "echo", "export", "local", "then", "fi", "done", "esac", "elif",
    )

    private val TOKEN_REGEX = Regex(
        pattern = "(//[^\\n]*|#[^\\n]*|/\\*[\\s\\S]*?\\*/|--[^\\n]*|" +
            "\"\"\"[\\s\\S]*?\"\"\"|'''[\\s\\S]*?'''|" +
            "\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|`(?:\\\\.|[^`\\\\])*`|" +
            "@[A-Za-z_][\\w.]*|" +
            "</?[A-Za-z][\\w:-]*|/?\\s*>|" +
            "\\b0[xX][0-9a-fA-F_]+\\b|\\b\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?\\b|" +
            "\\b[A-Za-z_][\\w]*\\b)",
    )

    private data class CacheKey(val lang: String, val code: String)

    // Bounded by character count (~512K chars) to cap memory across long sessions
    private val highlightCache = BoundedLruCache<CacheKey, AnnotatedString>(
        maxSize = 512 * 1024,
        sizeOf = { key, _ -> key.code.length.coerceAtLeast(1) },
    )

    fun getCached(code: String, language: String): AnnotatedString? =
        highlightCache.get(CacheKey(language.lowercase().trim(), code))

    fun highlightCached(code: String, language: String): AnnotatedString {
        val normLang = language.lowercase().trim()
        val key = CacheKey(normLang, code)
        return highlightCache.getOrPut(key) { highlightNormalized(code, normLang) }
    }

    fun highlight(code: String, language: String): AnnotatedString =
        highlightNormalized(code, language.lowercase().trim())

    private fun highlightNormalized(code: String, lang: String): AnnotatedString {
        if (lang == "diff" || lang == "patch") {
            return highlightDiff(code)
        }
        val isHashComment = lang in HASH_COMMENT_LANGS
        val isMarkup = lang in MARKUP_LANGS
        val isSql = lang == "sql"
        val isJson = lang == "json"

        return buildAnnotatedString {
            append(code)
            addStyle(plainStyle, 0, code.length)

            for (m in TOKEN_REGEX.findAll(code)) {
                val tok = m.value
                val start = m.range.first
                val end = m.range.last + 1

                val style: SpanStyle? = when {
                    tok.startsWith("/*") || tok.startsWith("//") -> commentStyle
                    tok.startsWith("#") && isHashComment -> commentStyle
                    tok.startsWith("--") && isSql -> commentStyle
                    tok[0] == '"' || tok[0] == '\'' || tok[0] == '`' -> {
                        if (isJson && isFollowedByColon(code, end)) tagStyle else stringStyle
                    }
                    tok[0] == '@' -> tagStyle
                    isMarkup && (tok[0] == '<' || tok[tok.length - 1] == '>') -> tagStyle
                    tok[0].isDigit() -> numberStyle
                    tok in COMMON_KEYWORDS -> keywordStyle
                    tok[0].isUpperCase() && tok.length > 1 && hasLowercase(tok) -> typeStyle
                    end < code.length && code[end] == '(' -> functionStyle
                    else -> null
                }

                if (style != null) {
                    addStyle(style, start, end)
                }
            }
        }
    }

    private fun isFollowedByColon(code: String, fromIndex: Int): Boolean {
        var p = fromIndex
        val len = code.length
        while (p < len && code[p].isWhitespace()) p++
        return p < len && code[p] == ':'
    }

    private fun hasLowercase(tok: String): Boolean {
        for (i in 1 until tok.length) {
            if (tok[i].isLowerCase()) return true
        }
        return false
    }

    private fun highlightDiff(code: String): AnnotatedString = buildAnnotatedString {
        val len = code.length
        var lineStart = 0
        while (lineStart <= len) {
            val nl = code.indexOf('\n', lineStart)
            val lineEnd = if (nl == -1) len else nl
            val start = length
            append(code, lineStart, lineEnd)
            if (nl != -1) append('\n')
            val end = length
            val lineLen = lineEnd - lineStart
            val style = when {
                lineLen > 0 && code[lineStart] == '+' && !(lineLen >= 3 && code[lineStart + 1] == '+' && code[lineStart + 2] == '+') ->
                    diffAddStyle
                lineLen > 0 && code[lineStart] == '-' && !(lineLen >= 3 && code[lineStart + 1] == '-' && code[lineStart + 2] == '-') ->
                    diffDelStyle
                lineLen >= 2 && code[lineStart] == '@' && code[lineStart + 1] == '@' ->
                    operatorStyle
                else -> plainStyle
            }
            addStyle(style, start, end)
            if (nl == -1) break
            lineStart = nl + 1
        }
    }

    fun fileExtensionFor(lang: String): String = when (lang.lowercase().trim()) {
        "javascript", "js" -> "js"
        "jsx" -> "jsx"
        "typescript", "ts" -> "ts"
        "tsx" -> "tsx"
        "python", "py" -> "py"
        "html", "htm", "web" -> "html"
        "css" -> "css"
        "json" -> "json"
        "rust", "rs" -> "rs"
        "cpp", "c++" -> "cpp"
        "c" -> "c"
        "cs", "csharp" -> "cs"
        "java" -> "java"
        "kotlin", "kt" -> "kt"
        "go" -> "go"
        "php" -> "php"
        "ruby", "rb" -> "rb"
        "sql" -> "sql"
        "bash", "sh", "shell", "zsh" -> "sh"
        "yaml", "yml" -> "yml"
        "xml" -> "xml"
        "svg" -> "svg"
        "markdown", "md" -> "md"
        else -> "txt"
    }

    fun isPreviewable(lang: String): Boolean {
        val l = lang.lowercase().trim()
        return l == "html" || l == "svg" || l == "xml" || l == "web"
    }
}
