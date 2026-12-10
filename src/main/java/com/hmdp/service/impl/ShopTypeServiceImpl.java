package com.hmdp.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.hmdp.entity.ShopType;
import com.hmdp.mapper.ShopTypeMapper;
import com.hmdp.service.IShopTypeService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.CACHE_SHOP_TYPE_LIST_KEY;
import static com.hmdp.utils.RedisConstants.CACHE_SHOP_TYPE_LIST_TTL;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType> implements IShopTypeService {

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public List<ShopType> queryTypeList() {
        // 接口一次返回全部分类，所以用一个固定的 Redis 键保存整个列表，值是一个 JSON 数组。
        String typeListJson = stringRedisTemplate.opsForValue().get(CACHE_SHOP_TYPE_LIST_KEY);
        if (StrUtil.isNotBlank(typeListJson)) {
            // 分类缓存的 JSON 最外层是数组 [...]，用 toList 还原成 List<ShopType>。
            // ShopType.class 指定每一项的类型。即使数组里只有一项，结果也是列表。
            return JSONUtil.toList(typeListJson, ShopType.class);
        }

        // 键不存在或已过期时再查询数据库，沿用接口原有的 sort 升序。
        List<ShopType> typeList = query().orderByAsc("sort").list();

        // 把查询结果序列化为 JSON 数组，写入时同时设置有效期。
        // 空列表也会缓存为 []，有效期内的请求可以直接返回空列表。
        stringRedisTemplate.opsForValue().set(CACHE_SHOP_TYPE_LIST_KEY, JSONUtil.toJsonStr(typeList),
                CACHE_SHOP_TYPE_LIST_TTL, TimeUnit.MINUTES);
        return typeList;
    }
}
