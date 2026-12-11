package com.hmdp.service.impl;

import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.hmdp.utils.RedisData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.*;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    private static final long LOGICAL_SHOP_TTL_SECONDS = 20L;
    private static final ExecutorService CACHE_REBUILD_EXECUTOR = Executors.newFixedThreadPool(10);

    @Autowired
    private StringRedisTemplate stringRedisTemplate;


    /**
     * 根据id查询商铺信息
     * @param id 商铺id
     * @return 商铺信息
     */
    @Override
    public Result queryById(Long id) {
//        //缓存穿透
//        Shop shop = queryWithPassThrough(id);

        // 逻辑过期后先返回缓存，由后台任务刷新。
        Shop shop = queryWithLogicalExpire(id);
        if (shop == null){
            return Result.fail("店铺不存在!!!");
        }

        //返回
        return Result.ok(shop);
    }

    /**
     * 更新商铺信息
     * @param shop 商铺信息
     * @return 更新结果
     */
    @Override
    @Transactional
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null){
            return Result.fail("店铺id不能为空");
        }
        //根据id更新数据库
        updateById(shop);
        //删除redis缓存
        stringRedisTemplate.delete(CACHE_SHOP_KEY + id);
        return Result.ok();
    }


    /**
     * 根据id查询商铺信息(缓存穿透方法)
     * @param id 商铺id
     * @return 商铺信息
     */
    public Shop queryWithPassThrough(Long id){
        //从redis查询商铺缓存
        String shopJson = stringRedisTemplate.opsForValue().get(CACHE_SHOP_KEY + id);
        //判断是否存在
        if(StrUtil.isNotBlank(shopJson)){
            // 店铺详情的 JSON 最外层是对象 {...}，用 toBean 还原成一个 Shop。
            Shop shop = JSONUtil.toBean(shopJson, Shop.class);
            return shop;
        }
        //判断命中的是否是空值
        if (shopJson != null){
            return null;
        }
        //不存在 根据id查询数据库
        Shop shop = getById(id);

        //不存在 返回错误
        if(shop == null){
            //将空值写入redis
            stringRedisTemplate.opsForValue().set(CACHE_SHOP_KEY + id, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }
        // 写入店铺 JSON 时同时设置过期时间，避免旧数据一直留在 Redis 中。
        // 缓存过期后，下一次查询会重新读数据库并回填缓存。
        stringRedisTemplate.opsForValue().set(CACHE_SHOP_KEY + id, JSONUtil.toJsonStr(shop),
                CACHE_SHOP_TTL, TimeUnit.MINUTES);
        return shop;
    }


    /**
     * 根据id查询商铺信息(缓存击穿,利用互斥锁方法)
     * @param id 商铺id
     * @return 商铺信息
     */
    public Shop queryWithMutex(Long id) {
        //从redis查询商铺缓存
        String cacheKey = CACHE_SHOP_KEY + id;
        String shopJson = stringRedisTemplate.opsForValue().get(cacheKey);
        //判断是否存在
        if (StrUtil.isNotBlank(shopJson)) {
            // 店铺详情的 JSON 最外层是对象 {...}，用 toBean 还原成一个 Shop。
            return JSONUtil.toBean(shopJson, Shop.class);
        }
        //判断命中的是否是空值
        if (shopJson != null) {
            return null;
        }

        //获取互斥锁
        String lockKey = LOCK_SHOP_KEY + id;
        if (!tryLock(lockKey)) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            return queryWithMutex(id);
        }

        try {
            // 第一次读缓存到拿锁之间，其他请求可能已经回填。
            shopJson = stringRedisTemplate.opsForValue().get(cacheKey);
            if (StrUtil.isNotBlank(shopJson)) {
                return JSONUtil.toBean(shopJson, Shop.class);
            }
            if (shopJson != null) {
                return null;
            }

            Shop shop = getById(id);
            if (shop == null) {
                stringRedisTemplate.opsForValue().set(cacheKey, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
                return null;
            }
            stringRedisTemplate.opsForValue().set(cacheKey, JSONUtil.toJsonStr(shop),
                    CACHE_SHOP_TTL, TimeUnit.MINUTES);
            return shop;
        } finally {
            unlock(lockKey);
        }
    }

    public Shop queryWithLogicalExpire(Long id) {
        String cacheKey = CACHE_SHOP_KEY + id;
        String lockKey = LOCK_SHOP_KEY + id;
        String shopJson = stringRedisTemplate.opsForValue().get(cacheKey);

        // 未预热、旧 key 到期或更新清缓存后，由持锁请求查库并初始化。
        while (shopJson == null) {
            if (!tryLock(lockKey)) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                shopJson = stringRedisTemplate.opsForValue().get(cacheKey);
                continue;
            }

            try {
                shopJson = stringRedisTemplate.opsForValue().get(cacheKey);
                if (shopJson == null) {
                    return saveShop2Redis(id, cacheKey);
                }
            } finally {
                unlock(lockKey);
            }
        }

        if (StrUtil.isBlank(shopJson)) {
            return null;
        }

        JSONObject cached = JSONUtil.parseObj(shopJson);
        Shop shop;
        if (cached.containsKey("expireTime") || cached.containsKey("data")) {
            RedisData redisData = JSONUtil.toBean(cached, RedisData.class);
            shop = JSONUtil.toBean((JSONObject) redisData.getData(), Shop.class);
            LocalDateTime expireTime = redisData.getExpireTime();
            if (expireTime != null && expireTime.isAfter(LocalDateTime.now())) {
                return shop;
            }
        } else {
            // 旧格式直接存储 Shop，读出来后进入同一个后台刷新分支。
            shop = JSONUtil.toBean(cached, Shop.class);
        }

        if (tryLock(lockKey)) {
            String observedValue = shopJson;
            try {
                CACHE_REBUILD_EXECUTOR.execute(() -> {
                    try {
                        // 缓存可能在抢锁前已被刷新或删除。
                        if (observedValue.equals(stringRedisTemplate.opsForValue().get(cacheKey))) {
                            saveShop2Redis(id, cacheKey);
                        }
                    } finally {
                        unlock(lockKey);
                    }
                });
            } catch (RejectedExecutionException e) {
                unlock(lockKey);
                throw e;
            }
        }
        return shop;
    }


    /**
     * 尝试获取锁
     * @param key 锁的key
     * @return 是否获取成功
     */
    private boolean tryLock(String key){
        Boolean flag = stringRedisTemplate.opsForValue().setIfAbsent(key, "1", 10, TimeUnit.MINUTES);
        return BooleanUtil.isTrue(flag);
    }

    /**
     * 释放锁
     * @param key 锁的key
     */
    private void unlock(String key) {
        stringRedisTemplate.delete(key);
    }


    private Shop saveShop2Redis(Long id, String cacheKey) {
        Shop shop = getById(id);
        if (shop == null) {
            stringRedisTemplate.opsForValue().set(cacheKey, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }

        RedisData redisData = new RedisData();
        redisData.setData(shop);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(LOGICAL_SHOP_TTL_SECONDS));
        stringRedisTemplate.opsForValue().set(cacheKey, JSONUtil.toJsonStr(redisData));
        return shop;
    }

}
