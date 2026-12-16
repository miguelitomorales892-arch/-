package com.hmdp.service;

import com.hmdp.dto.Result;
import com.hmdp.entity.Follow;
import com.baomidou.mybatisplus.spring.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IFollowService extends IService<Follow> {

    /** 关注或取消关注指定用户。 */
    Result follow(Long id, Boolean isFollow);

    /** 判断当前用户是否关注了指定用户。 */
    Result isFollow(Long id);

    /** 查询当前用户与指定用户共同关注的人。 */
    Result followCommons(Long id);
}
