package org.nearslot.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.nearslot.content.entity.UserPoints;

/** UserPoints Mapper。 */
@Mapper
public interface UserPointsMapper extends BaseMapper<UserPoints> {

    /**
     * 幂等建账户：INSERT IGNORE 在唯一键冲突时不抛异常，也**不会像普通 INSERT 冲突那样
     * 在已有记录上残留共享锁（S 锁）直到事务提交**（S 锁残留 + 后续 UPDATE 升 X 锁是
     * 并发首次入账死锁的根因）。
     */
    @Insert("INSERT IGNORE INTO user_points (user_id, balance, total_earned) VALUES (#{userId}, 0, 0)")
    int insertIgnoreZero(@Param("userId") Long userId);

    /**
     * 当前读加排他锁（X 锁）锁定账户行：把同一账户的并发入账串行化。
     * 所有入账统一按「锁账户行 → 查/写流水」的固定顺序加锁，杜绝交叉锁死锁。
     */
    @Select("SELECT user_id, balance, total_earned, updated_at FROM user_points WHERE user_id = #{userId} FOR UPDATE")
    UserPoints lockByUserId(@Param("userId") Long userId);
}
