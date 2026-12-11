package com.zhiyuan.kb.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * document 表 Mapper，使用 MyBatis-Plus 提供的通用 CRUD。
 */
@Mapper
public interface DocumentMapper extends BaseMapper<DocumentEntity> {
}
