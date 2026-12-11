package com.daytalk.app.data

/**
 * 零 C 扩展中文 Bigram FTS4 构建器与精确子串后过滤工具：
 * 1. 使用纯 SQLite WITH RECURSIVE 触发器对中文做相邻二字切分（Bigram）+ 孤立单字 + 小写英文/数字串，
 *    完全不依赖 ICU 或自定义 SQLite C 扩展，Android/JVM 行为 100% 一致；
 * 2. 查询禁止使用 FTS4 括号与显式 AND 语法（兼容未编译 SQLITE_ENABLE_FTS3_PARENTHESIS 的机型）；
 * 3. 配合 BATCH=256 精确子串回查，根除 Bigram 跨位置拼接带来的假阳性。
 */
object FtsSqlBuilder {

    /**
     * Kotlin 侧纯函数 Bigram 分词器（与 SQLite 触发器语义严格一致），用于构建无括号 FTS4 MATCH 串。
     */
    fun tokenizeForFts(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val tokens = LinkedHashSet<String>()
        val asciiBuf = StringBuilder()
        var prevHan: Char? = null
        var prevHanPaired = false

        fun flushAscii() {
            if (asciiBuf.isNotEmpty()) {
                tokens.add(asciiBuf.toString())
                asciiBuf.setLength(0)
            }
        }

        fun flushHan() {
            val h = prevHan
            if (h != null && !prevHanPaired) {
                tokens.add(h.toString())
            }
            prevHan = null
            prevHanPaired = false
        }

        for (ch in text) {
            when {
                isHan(ch) -> {
                    flushAscii()
                    val p = prevHan
                    if (p != null) {
                        tokens.add("$p$ch")
                        prevHanPaired = true
                    } else {
                        prevHanPaired = false
                    }
                    prevHan = ch
                }
                isAsciiWord(ch) -> {
                    flushHan()
                    asciiBuf.append(ch.lowercaseChar())
                }
                else -> {
                    flushAscii()
                    flushHan()
                }
            }
        }
        flushAscii()
        flushHan()
        return tokens.toList()
    }

    /**
     * 构造不含括号与显式 AND 的安全 FTS4 MATCH 查询串（空格即隐式 AND）。
     * 单汉字查询返回 null，调用方自动降级为 instr() / LIKE 扫描避免低效通配。
     */
    fun buildSafeFtsMatchQuery(rawQuery: String): String? {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length == 1 && isHan(trimmed[0])) return null
        val toks = tokenizeForFts(trimmed)
        if (toks.isEmpty()) return null
        return toks.joinToString(" ")
    }

    /**
     * 对 FTS4 候选行做精确子串后过滤（忽略大小写），彻底消除 Bigram 假阳性。
     */
    fun matchesAllTermsExact(haystack: String, rawQuery: String): Boolean {
        val terms = rawQuery.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return false
        val lower = haystack.lowercase()
        return terms.all { lower.contains(it.lowercase()) }
    }

    /**
     * 生成纯 SQLite WITH RECURSIVE 中文 Bigram + ASCII 词元计算表达式。
     * 注意：输入字段表达式由受信任内部列名传入（如 new.text）。
     */
    fun sqliteBigramExpr(columnExpr: String): String = """
        (
            WITH RECURSIVE chars(i, n, ch, is_han, is_alnum, next_han, next_alnum, prev_han, alnum_run) AS (
                SELECT 1, length($columnExpr),
                       substr($columnExpr, 1, 1),
                       CASE WHEN unicode(substr($columnExpr, 1, 1)) BETWEEN 19968 AND 40959 THEN 1 ELSE 0 END,
                       CASE WHEN (unicode(substr($columnExpr, 1, 1)) BETWEEN 48 AND 57)
                              OR (unicode(substr($columnExpr, 1, 1)) BETWEEN 65 AND 90)
                              OR (unicode(substr($columnExpr, 1, 1)) BETWEEN 97 AND 122) THEN 1 ELSE 0 END,
                       CASE WHEN length($columnExpr) > 1 AND unicode(substr($columnExpr, 2, 1)) BETWEEN 19968 AND 40959 THEN 1 ELSE 0 END,
                       CASE WHEN length($columnExpr) > 1 AND (
                              (unicode(substr($columnExpr, 2, 1)) BETWEEN 48 AND 57)
                           OR (unicode(substr($columnExpr, 2, 1)) BETWEEN 65 AND 90)
                           OR (unicode(substr($columnExpr, 2, 1)) BETWEEN 97 AND 122)) THEN 1 ELSE 0 END,
                       0,
                       CASE WHEN (unicode(substr($columnExpr, 1, 1)) BETWEEN 48 AND 57)
                              OR (unicode(substr($columnExpr, 1, 1)) BETWEEN 65 AND 90)
                              OR (unicode(substr($columnExpr, 1, 1)) BETWEEN 97 AND 122)
                            THEN lower(substr($columnExpr, 1, 1)) ELSE '' END
                WHERE length($columnExpr) > 0
                UNION ALL
                SELECT i + 1, n,
                       substr($columnExpr, i + 1, 1),
                       CASE WHEN unicode(substr($columnExpr, i + 1, 1)) BETWEEN 19968 AND 40959 THEN 1 ELSE 0 END,
                       CASE WHEN (unicode(substr($columnExpr, i + 1, 1)) BETWEEN 48 AND 57)
                              OR (unicode(substr($columnExpr, i + 1, 1)) BETWEEN 65 AND 90)
                              OR (unicode(substr($columnExpr, i + 1, 1)) BETWEEN 97 AND 122) THEN 1 ELSE 0 END,
                       CASE WHEN i + 1 < n AND unicode(substr($columnExpr, i + 2, 1)) BETWEEN 19968 AND 40959 THEN 1 ELSE 0 END,
                       CASE WHEN i + 1 < n AND (
                              (unicode(substr($columnExpr, i + 2, 1)) BETWEEN 48 AND 57)
                           OR (unicode(substr($columnExpr, i + 2, 1)) BETWEEN 65 AND 90)
                           OR (unicode(substr($columnExpr, i + 2, 1)) BETWEEN 97 AND 122)) THEN 1 ELSE 0 END,
                       is_han,
                       CASE WHEN (unicode(substr($columnExpr, i + 1, 1)) BETWEEN 48 AND 57)
                              OR (unicode(substr($columnExpr, i + 1, 1)) BETWEEN 65 AND 90)
                              OR (unicode(substr($columnExpr, i + 1, 1)) BETWEEN 97 AND 122)
                            THEN alnum_run || lower(substr($columnExpr, i + 1, 1)) ELSE '' END
                FROM chars WHERE i < n
            ),
            toks(tok) AS (
                SELECT ch || substr($columnExpr, i + 1, 1)
                FROM chars WHERE is_han = 1 AND next_han = 1
                UNION ALL
                SELECT ch
                FROM chars WHERE is_han = 1 AND prev_han = 0 AND next_han = 0
                UNION ALL
                SELECT alnum_run
                FROM chars WHERE is_alnum = 1 AND next_alnum = 0
            )
            SELECT COALESCE(group_concat(tok, ' '), '') FROM toks
        )
    """.trimIndent()

    fun installSchemaSqlStatements(): List<String> {
        val lineExpr = sqliteBigramExpr("COALESCE(new.cloudText, new.text)")
        val eventExpr = sqliteBigramExpr("new.title || ' ' || new.summary || ' ' || new.pointsJson")
        return listOf(
            // 独立 FTS4 虚拟表（不受 Room 自动清理 room_fts_content_sync_* 影响）
            "CREATE VIRTUAL TABLE IF NOT EXISTS lines_fts USING fts4(tokens)",
            "CREATE VIRTUAL TABLE IF NOT EXISTS events_fts USING fts4(tokens)",

            // transcript_lines Bigram 同步触发器
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_fts_lines_ai AFTER INSERT ON transcript_lines
            WHEN new.deleted = 0
            BEGIN
                INSERT INTO lines_fts(docid, tokens) VALUES (new.id, $lineExpr);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_fts_lines_au AFTER UPDATE OF text, cloudText, deleted ON transcript_lines
            BEGIN
                DELETE FROM lines_fts WHERE docid = old.id;
                INSERT INTO lines_fts(docid, tokens)
                SELECT new.id, $lineExpr WHERE new.deleted = 0;
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_fts_lines_ad AFTER DELETE ON transcript_lines
            BEGIN
                DELETE FROM lines_fts WHERE docid = old.id;
            END
            """.trimIndent(),

            // memory_events Bigram 同步触发器
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_fts_events_ai AFTER INSERT ON memory_events
            WHEN new.deleted = 0
            BEGIN
                INSERT INTO events_fts(docid, tokens) VALUES (new.id, $eventExpr);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_fts_events_au AFTER UPDATE OF title, summary, pointsJson, deleted ON memory_events
            BEGIN
                DELETE FROM events_fts WHERE docid = old.id;
                INSERT INTO events_fts(docid, tokens)
                SELECT new.id, $eventExpr WHERE new.deleted = 0;
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_fts_events_ad AFTER DELETE ON memory_events
            BEGIN
                DELETE FROM events_fts WHERE docid = old.id;
            END
            """.trimIndent(),

            // history_bounds 区间最大跨度维护触发器（把全表重叠扫描压成 B-tree 范围扫）
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_bounds_chunks_ai AFTER INSERT ON audio_chunks
            BEGIN
                INSERT INTO history_bounds(sourceTable, maxDurationMs)
                VALUES ('audio_chunks', MAX(0, new.endAtMs - new.startAtMs))
                ON CONFLICT(sourceTable) DO UPDATE SET
                    maxDurationMs = MAX(history_bounds.maxDurationMs, excluded.maxDurationMs);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_bounds_lines_ai AFTER INSERT ON transcript_lines
            BEGIN
                INSERT INTO history_bounds(sourceTable, maxDurationMs)
                VALUES ('transcript_lines', MAX(0, new.endAtMs - new.startAtMs))
                ON CONFLICT(sourceTable) DO UPDATE SET
                    maxDurationMs = MAX(history_bounds.maxDurationMs, excluded.maxDurationMs);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER IF NOT EXISTS daytalk_bounds_events_ai AFTER INSERT ON memory_events
            BEGIN
                INSERT INTO history_bounds(sourceTable, maxDurationMs)
                VALUES ('memory_events', MAX(0, new.endAtMs - new.startAtMs))
                ON CONFLICT(sourceTable) DO UPDATE SET
                    maxDurationMs = MAX(history_bounds.maxDurationMs, excluded.maxDurationMs);
            END
            """.trimIndent(),
        )
    }

    private fun isHan(ch: Char): Boolean = ch.code in 0x4E00..0x9FFF

    private fun isAsciiWord(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
}
