package com.hmdp.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.hmdp.utils.CacheClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.CACHE_SHOP_KEY;

/**
 * 处理店铺详情的查询和更新。
 * 查询时把店铺 ID 和查库方法交给 CacheClient，再把取得的店铺信息包装成接口返回值。
 * 更新时先改 MySQL，再删除 Redis 中对应的店铺详情。
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    // 写缓存时，把当前时间加 20 秒记到 expireTime 里。到点以后，有人来查才会尝试刷新。
    private static final long LOGICAL_SHOP_TTL_SECONDS = 20L;

    private final CacheClient cacheClient;
    private final StringRedisTemplate stringRedisTemplate;

    public ShopServiceImpl(CacheClient cacheClient, StringRedisTemplate stringRedisTemplate) {
        this.cacheClient = cacheClient;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 按 ID 查询店铺详情，并用 Result 把结果返回给前端。
     * <p>以店铺 42 为例，工具类会用 {@code CACHE_SHOP_KEY} 和 ID 拼出 {@code cache:shop:42}。
     * Redis 里存的是 JSON，传入 {@code Shop.class} 是为了把 JSON 转回 Shop 对象。
     * {@code this::getById} 把查库方法交给工具类，工具类需要查 MySQL 时才调用它。
     * 缓存已经到了刷新时间时，接口可以先返回手上的数据，工具类会让抢到锁的请求在后台刷新。
     *
     * @param id 店铺 ID
     * @return 店铺详情，或店铺不存在的业务错误
     */
    @Override
    public Result queryById(Long id) {
        // 下面两种写法供对照。它们在 Redis 中存的是普通的 Shop JSON，key 用 cache:shop:ttl: 开头。
        // 正式的逻辑过期缓存还要保存 expireTime，所以用了另一套 key。切换查询方式时，更新也要删对应的 key。
        //
        // 缓存穿透。MySQL 查不到店铺时，先在 Redis 中存一个短期的空字符串。
        // 下次查同一个 ID，读到这个空字符串就可以返回店铺不存在，省一次 MySQL 查询。
        // Shop shop = cacheClient.queryWithPassThrough(
        //         CACHE_SHOP_KEY + "ttl:", id, Shop.class, this::getById, 30L, TimeUnit.MINUTES);
        //
        // 缓存击穿。热门店铺的 Redis key 到期时，多个请求可能同时读不到缓存。
        // 抢到锁的请求负责查 MySQL 并写缓存，其他请求等一会儿再读 Redis。
        // Shop shop = cacheClient.queryWithMutex(
        //         CACHE_SHOP_KEY + "ttl:", id, Shop.class, this::getById, 30L, TimeUnit.MINUTES);
        //
        Shop shop = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, id, Shop.class, this::getById, LOGICAL_SHOP_TTL_SECONDS, TimeUnit.SECONDS);
        // MySQL 查不到店铺，或 Redis 已存了表示店铺不存在的空字符串时，工具类返回 null。
        if (shop == null) {
            return Result.fail("店铺不存在!!!");
        }
        return Result.ok(shop);
    }

    /**
     * 按 ID 更新 MySQL 中的店铺，再删掉该店铺的详情缓存。
     * 删除后，如果查询时 Redis 里已经没有这个 key，CacheClient 就会查 MySQL 并写入新缓存。
     *
     * @param shop 要更新的店铺信息，包含店铺 ID
     * @return 更新结果，或缺少店铺 ID 的业务错误
     */
    @Override
    @Transactional
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null) {
            return Result.fail("店铺id不能为空");
        }
        updateById(shop);
        // 用与查询方法相同的前缀和 ID 拼出 key，删掉这家店铺的旧详情。
        stringRedisTemplate.delete(CACHE_SHOP_KEY + id);
        return Result.ok();
    }
}
