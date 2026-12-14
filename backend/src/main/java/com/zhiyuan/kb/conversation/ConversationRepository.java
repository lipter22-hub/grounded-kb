package com.zhiyuan.kb.conversation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 会话与消息的数据访问层（JdbcTemplate，直接读写 V5__conversation.sql 建的表）。
 *
 * <p>表结构要点：{@code conversation(id, summary, summarized_until, created_at, updated_at)} 与
 * {@code chat_message(id, conversation_id, role, content, citations JSONB, created_at)}。
 * 消息按 BIGSERIAL id 升序即写入顺序，摘要游标 {@code summarized_until} 指向最后一条已被摘要覆盖的消息 id。</p>
 */
@Repository
public class ConversationRepository {

    private static final String MESSAGE_COLUMNS =
            "id, conversation_id, role, content, citations::text AS citations_json, created_at";

    private static final RowMapper<MessageRow> MESSAGE_ROW_MAPPER = (rs, rowNum) -> new MessageRow(
            rs.getLong("id"),
            rs.getLong("conversation_id"),
            rs.getString("role"),
            rs.getString("content"),
            rs.getString("citations_json"),
            readOffsetDateTime(rs, "created_at"));

    private final JdbcTemplate jdbcTemplate;

    public ConversationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 创建一个新会话（只写默认值，返回 BIGSERIAL 生成的 id）。
     *
     * @return 新会话 id
     */
    public long createConversation() {
        Long id = jdbcTemplate.queryForObject("INSERT INTO conversation DEFAULT VALUES RETURNING id", Long.class);
        if (id == null) {
            throw new IllegalStateException("创建会话失败：数据库未返回会话 id");
        }
        return id;
    }

    /**
     * 按 id 查询会话。
     *
     * @param conversationId 会话 id
     * @return 会话行；不存在时为空
     */
    public Optional<ConversationRow> findConversation(long conversationId) {
        List<ConversationRow> rows = jdbcTemplate.query("""
                SELECT id, summary, summarized_until, created_at, updated_at
                FROM conversation
                WHERE id = ?
                """, (rs, rowNum) -> new ConversationRow(
                rs.getLong("id"),
                rs.getString("summary"),
                rs.getLong("summarized_until"),
                readOffsetDateTime(rs, "created_at"),
                readOffsetDateTime(rs, "updated_at")), conversationId);
        return rows.stream().findFirst();
    }

    /**
     * 追加一条消息。
     *
     * @param conversationId 会话 id
     * @param role           user / assistant
     * @param content        消息文本
     * @param citationsJson  引用 JSON 字符串；为 null 时写入 SQL NULL（user 消息用）
     */
    public void appendMessage(long conversationId, String role, String content, String citationsJson) {
        if (citationsJson == null) {
            jdbcTemplate.update("""
                    INSERT INTO chat_message (conversation_id, role, content, citations)
                    VALUES (?, ?, ?, NULL)
                    """, conversationId, role, content);
        } else {
            jdbcTemplate.update("""
                    INSERT INTO chat_message (conversation_id, role, content, citations)
                    VALUES (?, ?, ?, CAST(? AS jsonb))
                    """, conversationId, role, content, citationsJson);
        }
    }

    /**
     * 查询会话的全部消息，按 id 升序。
     *
     * @param conversationId 会话 id
     * @return 消息列表（无消息时为空列表）
     */
    public List<MessageRow> listMessages(long conversationId) {
        return jdbcTemplate.query("SELECT " + MESSAGE_COLUMNS
                + " FROM chat_message WHERE conversation_id = ? ORDER BY id ASC", MESSAGE_ROW_MAPPER, conversationId);
    }

    /**
     * 查询 id 大于 {@code afterMessageId} 的消息（即尚未被摘要覆盖的消息），按 id 升序。
     *
     * @param conversationId 会话 id
     * @param afterMessageId 游标（通常传 summarized_until；传 0 表示全部消息）
     * @return 消息列表
     */
    public List<MessageRow> listMessagesAfter(long conversationId, long afterMessageId) {
        return jdbcTemplate.query("SELECT " + MESSAGE_COLUMNS
                        + " FROM chat_message WHERE conversation_id = ? AND id > ? ORDER BY id ASC",
                MESSAGE_ROW_MAPPER, conversationId, afterMessageId);
    }

    /**
     * 查询 id 落在 {@code (afterMessageId, upToId]} 区间内的消息，按 id 升序。
     *
     * @param conversationId 会话 id
     * @param afterMessageId 开区间下界（不含）
     * @param upToId         闭区间上界（含）
     * @return 消息列表
     */
    public List<MessageRow> listMessagesBetween(long conversationId, long afterMessageId, long upToId) {
        return jdbcTemplate.query("SELECT " + MESSAGE_COLUMNS
                        + " FROM chat_message WHERE conversation_id = ? AND id > ? AND id <= ? ORDER BY id ASC",
                MESSAGE_ROW_MAPPER, conversationId, afterMessageId, upToId);
    }

    /**
     * 统计 id 大于 {@code afterMessageId} 的消息数（即未摘要消息数）。
     *
     * @param conversationId 会话 id
     * @param afterMessageId 游标（通常传 summarized_until）
     * @return 消息数
     */
    public int countMessagesAfter(long conversationId, long afterMessageId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE conversation_id = ? AND id > ?",
                Integer.class, conversationId, afterMessageId);
        return count == null ? 0 : count;
    }

    /**
     * 更新会话摘要与摘要游标。
     *
     * @param conversationId 会话 id
     * @param summary        新摘要
     * @param summarizedUntil 最后一条被摘要覆盖的消息 id
     */
    public void updateSummary(long conversationId, String summary, long summarizedUntil) {
        jdbcTemplate.update("""
                UPDATE conversation
                SET summary = ?, summarized_until = ?, updated_at = now()
                WHERE id = ?
                """, summary, summarizedUntil, conversationId);
    }

    /**
     * 刷新会话的 updated_at（追加消息后调用，用于会话列表/排序）。
     *
     * @param conversationId 会话 id
     */
    public void touch(long conversationId) {
        jdbcTemplate.update("UPDATE conversation SET updated_at = now() WHERE id = ?", conversationId);
    }

    /** 读取 timestamptz 列；个别驱动/代理返回 Timestamp 时兜底转换，避免直接 getObject 失败。 */
    private static OffsetDateTime readOffsetDateTime(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        if (value != null) {
            return value;
        }
        java.sql.Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant().atOffset(java.time.ZoneOffset.UTC);
    }
}
