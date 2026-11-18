package org.nearslot.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.nearslot.content.entity.UserNotification;

/** 站内通知 Mapper（BL-OPS-02）。 */
@Mapper
public interface UserNotificationMapper extends BaseMapper<UserNotification> {
}
