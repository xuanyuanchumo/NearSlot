package org.nearslot.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.nearslot.content.entity.ContentReport;

/** 内容举报工单 Mapper（BL-CONTENT-03）。 */
@Mapper
public interface ContentReportMapper extends BaseMapper<ContentReport> {
}
