package org.nearslot.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.nearslot.content.entity.PointsLog;

/** PointsLog Mapper。 */
@Mapper
public interface PointsLogMapper extends BaseMapper<PointsLog> {

    /**
     * 当前读幂等检查（FOR UPDATE 绕过事务早期快照 ReadView）：
     * 在持有账户行 X 锁后调用，保证一定能看到前序已提交事务写入的流水。
     */
    @Select("SELECT id, user_id, change_amount, balance_after, source, biz_id, remark, created_at "
        + "FROM points_log WHERE user_id = #{userId} AND source = #{source} AND biz_id = #{bizId} "
        + "LIMIT 1 FOR UPDATE")
    PointsLog selectByBizForUpdate(@Param("userId") Long userId, @Param("source") String source,
                                   @Param("bizId") Long bizId);
}
