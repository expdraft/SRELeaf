package com.sreleaf.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sreleaf.agent.entity.KbDocument;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface KbDocumentMapper extends BaseMapper<KbDocument> {

    @Select("""
            SELECT id, user_id, file_name, file_hash, file_size, storage_path,
                   status, chunk_count, error_msg, created_at, updated_at
            FROM kb_document
            WHERE user_id = #{userId}
            ORDER BY created_at DESC, id DESC
            LIMIT #{offset}, #{size}
            """)
    List<KbDocument> selectPageByUserId(@Param("userId") Long userId,
                                        @Param("offset") long offset,
                                        @Param("size") int size);
}
