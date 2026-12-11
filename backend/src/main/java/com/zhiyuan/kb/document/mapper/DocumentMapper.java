package com.zhiyuan.kb.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

/**
 * document 表 Mapper，使用 MyBatis-Plus 提供的通用 CRUD。
 */
@Mapper
public interface DocumentMapper extends BaseMapper<DocumentEntity> {

    /**
     * 按状态聚合文档数量（任务看板用），避免把全表状态拉到内存里再统计。
     *
     * @return 每个状态一行；没有文档的状态不会出现
     */
    @Select("SELECT status, COUNT(*) AS amount FROM document GROUP BY status")
    List<DocumentStatusCount> countByStatus();
}
