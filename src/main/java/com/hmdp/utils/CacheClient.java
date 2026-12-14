package com.hmdp.utils;

import cn.hutool.json.JSONUtil;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Type;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.hmdp.utils.RedisConstants.CACHE_NULL_TTL;

/**
 * 把业务对象转成 JSON 存到 Redis 中，需要时再读回 Java 对象。
 * 调用方告诉工具类要查哪个 ID、JSON 要转成什么类型，以及需要查数据库时调用哪个方法。
 * <p>这里区分 Redis GET 的两种结果。{@code null} 表示 key 不存在，
 * {@code ""} 表示 key 存在，值是之前查不到数据时写入的标记。</p>
 */
@Slf4j
@Component
public class CacheClient {
    private static final String LOCK_KEY_PREFIX = "lock:cache:";
    // 这 10 秒用于锁 key。程序异常退出时，Redis 到点会释放这把锁。
    // 缓存里完全没值的请求，也用这个时间来判断是否已经等太久。
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);
    // 加锁时会存一个随机字符串。解锁时让 Redis 在同一次操作里先比较字符串，再决定是否删除。
    // 如果旧锁到期后已经有人重新加锁，随机字符串就会不同，之前的请求也就删不了新锁。
    private static final RedisScript<Long> UNLOCK_SCRIPT = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;
    // 后台任务负责刷新逻辑过期的缓存，请求线程可以先把读到的那份数据返回。
    private final ExecutorService rebuildExecutor = Executors.newFixedThreadPool(10);

    public CacheClient(StringRedisTemplate redis, JsonMapper jsonMapper) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
    }

    /**
     * 把对象转成 JSON 字符串，并给 Redis key 设置过期时间。
     * 例如 time 传 30、unit 传 MINUTES，就会给这个 key 设置 30 分钟的过期时间。
     * 到期后再执行 GET，会读到 null，表示缓存没命中。
     *
     * @param key 完整的 Redis key
     * @param value 要缓存的对象
     * @param time Redis TTL 的数值
     * @param unit Redis TTL 的时间单位
     */
    public void set(String key, Object value, long time, TimeUnit unit) {
        redis.opsForValue().set(key, jsonMapper.writeValueAsString(value), time, unit);
    }

    /**
     * 把业务对象放进 RedisData 的 data 字段，把下次该刷新的时间放进 expireTime 字段。
     * 例如现在是 10:00，传入 20 秒，expireTime 就是 10:00:20。
     * 这里调用 SET 时只传 key 和整段 JSON。下一次有人查询，Java 才会检查 JSON 里的时间。
     * 如果已经到点，读出来的这份数据仍然可以先返回，后台再去数据库取新数据。
     *
     * @param key 完整的 Redis key
     * @param value 要缓存的对象
     * @param time 从写入时算起，过多久可以刷新这份数据
     * @param unit 有效时长的时间单位
     */
    public void setWithLogicalExpire(String key, Object value, long time, TimeUnit unit) {
        RedisData cache = new RedisData();
        cache.setData(value);
        cache.setExpireTime(LocalDateTime.now().plus(Duration.of(time, unit.toChronoUnit())));
        redis.opsForValue().set(key, jsonMapper.writeValueAsString(cache));
    }

    /**
     * 处理缓存穿透。以查询一个不存在的店铺为例，第一次查 MySQL 得到 null 后，
     * 在 Redis 里为这个 ID 存一个 2 分钟的空字符串。这两分钟里再次查同一个 ID 时，
     * 读到空字符串就能知道店铺不存在，省掉重复的数据库查询。
     * Redis 有普通 JSON 时将其转回对象，GET 返回 null 时才调用查库函数。
     *
     * @param keyPrefix 缓存 key 前缀
     * @param id 业务 ID，同时作为查库函数的参数
     * @param type JSON 反序列化的目标类型
     * @param databaseFallback 例如店铺服务传入的 this::getById，Redis 里没有该 key 时才调用
     * @param time 成功查到业务数据时写入的 Redis TTL
     * @param unit Redis TTL 的时间单位，空值标记单独使用项目设定的短 TTL
     * @param <R> 业务对象类型
     * @param <ID> 业务 ID 类型
     * @return 查询到的对象，或者表示数据不存在的 null
     */
    public <R, ID> R queryWithPassThrough(String keyPrefix, ID id, Class<R> type,
                                         Function<ID, R> databaseFallback, long time, TimeUnit unit) {
        String key = keyPrefix + id;
        String json = redis.opsForValue().get(key);
        if (json != null) {
            return readTtlCache(json, type);
        }
        return loadTtlCache(key, databaseFallback.apply(id), time, unit);
    }

    /**
     * 处理缓存击穿。热门店铺的 Redis key 到期时，多个请求可能同时读到 null。
     * 这些请求会抢同一把锁。抢到锁的请求先再读一次 Redis，确认仍是 null 才查数据库。
     * 没抢到锁的请求等 50 毫秒再读 Redis。只要有人已经把数据写回，就能直接返回。
     * 查到的数据按调用方指定的 Redis TTL 保存，查不到时存空字符串。
     *
     * @param keyPrefix 缓存 key 前缀
     * @param id 业务 ID，用来拼缓存 key，也会传给查库函数
     * @param type 要从 JSON 还原成的 Java 类型
     * @param databaseFallback 持锁后确认缓存还没有值时调用的查库函数
     * @param time 查到数据后设置的 Redis 过期时长
     * @param unit Redis 过期时长的时间单位
     * @param <R> 要返回的数据类型
     * @param <ID> 业务 ID 类型
     * @return 查询到的对象，或者表示数据不存在的 null
     */
    public <R, ID> R queryWithMutex(String keyPrefix, ID id, Class<R> type,
                                   Function<ID, R> databaseFallback, long time, TimeUnit unit) {
        String key = keyPrefix + id;
        return queryWithLockedLoad(key, json -> readTtlCache(json, type),
                () -> loadTtlCache(key, databaseFallback.apply(id), time, unit));
    }

    /**
     * 用逻辑过期处理缓存击穿。先看 Redis 里能否读到数据，再决定怎么处理。
     * <ol>
     *     <li>GET 返回 null。抢到锁的请求再读一次 Redis，仍读不到时先查数据库再返回。</li>
     *     <li>GET 返回空字符串。之前查库确认数据不存在，直接返回 null。</li>
     *     <li>GET 返回 JSON。还没到 expireTime 就直接返回。到了刷新时间也可以先返回这份数据，
     *         抢到锁的请求会另外启动后台任务，去数据库查新值。</li>
     * </ol>
     * 旧版缓存只存了业务对象，也能直接读。读到后按需要刷新的数据处理，后台会把同一个 key 写成新格式。
     *
     * @param keyPrefix 缓存 key 前缀
     * @param id 业务 ID，同时作为查库函数的参数
     * @param type JSON 反序列化的目标类型
     * @param databaseFallback 查库函数。缓存完全没有数据时由当前请求调用，后台刷新时由后台线程调用
     * @param time 成功回填数据后的逻辑有效时长
     * @param unit 逻辑有效时长的时间单位
     * @param <R> 业务对象类型
     * @param <ID> 业务 ID 类型
     * @return 查询到的对象，或者表示数据不存在的 null
     */
    public <R, ID> R queryWithLogicalExpire(String keyPrefix, ID id, Class<R> type,
                                           Function<ID, R> databaseFallback, long time, TimeUnit unit) {
        String key = keyPrefix + id;
        Supplier<R> loadAndCache = () -> loadLogicalCache(key, databaseFallback.apply(id), time, unit);
        return queryWithLockedLoad(key, json -> readLogicalCache(key, json, type, loadAndCache::get), loadAndCache);
    }

    // 互斥锁查询和逻辑过期查询都用这段代码处理 GET 返回 null 的情况。
    // readCached 负责把读到的 JSON 转成返回值，loadAndCache 负责查库并把结果写回 Redis。
    private <R> R queryWithLockedLoad(String key, Function<String, R> readCached, Supplier<R> loadAndCache) {
        String lockKey = LOCK_KEY_PREFIX + key;
        String json = redis.opsForValue().get(key);
        long waitStarted = System.nanoTime();

        // 只有 Redis 里完全没有这个 key 时才进入循环。已有 JSON 或空字符串都可以交给读取方法处理。
        while (json == null) {
            String owner = tryLock(lockKey);
            if (owner == null) {
                // 其他请求可能正在查数据库。先等一会儿，再看看那次查询是否已经把缓存写好。
                waitForColdCache(key, waitStarted);
                json = redis.opsForValue().get(key);
                continue;
            }

            // 只有当前请求确实拿到了锁，才进入这个 try/finally。
            try {
                // 第一次 GET 到成功拿锁之间，另一个请求可能已经写好了缓存，所以拿锁后还要再查一次。
                json = redis.opsForValue().get(key);
                if (json == null) {
                    return loadAndCache.get();
                }
            } finally {
                // 提前返回或者查库抛异常时，也要释放这次拿到的锁。
                unlock(lockKey, owner);
            }
        }
        return readCached.apply(json);
    }

    private <R> R readLogicalCache(String key, String json, Class<R> type, Runnable rebuild) {
        // Redis key 的值为空字符串，代表查库时已经确认数据不存在。
        if (json.isEmpty()) {
            return null;
        }

        JsonNode cached = jsonMapper.readTree(json);
        JsonNode expiry = cached.get("expireTime");
        // 旧格式的整个 JSON 就是业务对象。新格式把业务对象放在 data 字段中。
        R value = readValue(expiry == null ? cached : cached.get("data"), type);
        LocalDateTime expiresAt = readExpiry(expiry);
        if (expiresAt == null || !expiresAt.isAfter(LocalDateTime.now())) {
            // 读到旧格式，或数据已经到了刷新时间，都可以先用当前值，再尝试启动后台任务。
            refresh(key, json, rebuild);
        }
        return value;
    }

    private <R> R readTtlCache(String json, Class<R> type) {
        return json.isEmpty() ? null : readValue(jsonMapper.readTree(json), type);
    }

    private <R> R loadTtlCache(String key, R value, long time, TimeUnit unit) {
        if (value == null) {
            cacheEmptyValue(key);
        } else {
            set(key, value, time, unit);
        }
        return value;
    }

    private <R> R loadLogicalCache(String key, R value, long time, TimeUnit unit) {
        if (value == null) {
            cacheEmptyValue(key);
        } else {
            setWithLogicalExpire(key, value, time, unit);
        }
        return value;
    }

    // 空字符串只存 CACHE_NULL_TTL 分钟。短时间内可以省掉重复查库，到期后可以重新确认数据库里是否有了这条数据。
    private void cacheEmptyValue(String key) {
        redis.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
    }

    private void refresh(String key, String observedValue, Runnable rebuild) {
        String lockKey = LOCK_KEY_PREFIX + key;
        String owner = tryLock(lockKey);
        if (owner == null) {
            // 已有请求拿到了这把锁，当前请求直接返回刚才读到的数据。
            return;
        }

        try {
            rebuildExecutor.execute(() -> {
                try {
                    // observedValue 是刚才读到的那份 JSON。任务排队时有人可能写了新值，或更新店铺时删掉了 key。
                    // 开始查数据库前再读一次，只有旧值还在才执行这次刷新。
                    if (observedValue.equals(redis.opsForValue().get(key))) {
                        rebuild.run();
                    }
                } catch (RuntimeException e) {
                    log.warn("刷新缓存失败，key={}", key, e);
                } finally {
                    unlock(lockKey, owner);
                }
            });
        } catch (RejectedExecutionException e) {
            // 线程池拒绝接收任务时，直接在当前线程里把这次拿到的锁释放掉。
            unlock(lockKey, owner);
            log.warn("无法提交缓存刷新任务，key={}", key, e);
        }
    }

    // setIfAbsent 会在锁 key 缺失时同时写入随机字符串和过期时间。
    // 返回这个字符串作为加锁成功的凭据，后面释放锁还要用到它。
    private String tryLock(String lockKey) {
        String owner = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(lockKey, owner, LOCK_TTL);
        return Boolean.TRUE.equals(acquired) ? owner : null;
    }

    private void unlock(String lockKey, String owner) {
        redis.execute(UNLOCK_SCRIPT, List.of(lockKey), owner);
    }

    // 等 50 毫秒后再读 Redis。等得太久时抛出超时错误，让调用方知道这次查询没能在时限内完成。
    private void waitForColdCache(String key, long waitStarted) {
        if (System.nanoTime() - waitStarted >= LOCK_TTL.toNanos()) {
            throw new IllegalStateException("等待缓存重建超时，key=" + key);
        }
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待缓存重建时被中断，key=" + key, e);
        }
    }

    private LocalDateTime readExpiry(JsonNode expiry) {
        // 旧版 Hutool 把过期时间存成毫秒数，先把它转回本地时间，再与现在的时间比较。
        if (expiry != null && expiry.isIntegralNumber()) {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(expiry.asLong()), ZoneId.systemDefault());
        }
        return jsonMapper.treeToValue(expiry, LocalDateTime.class);
    }

    private <R> R readValue(JsonNode json, Class<R> type) {
        try {
            return jsonMapper.treeToValue(json, type);
        } catch (JacksonException e) {
            // Jackson 读取旧 JSON 失败时，再让原先的 Hutool 尝试读一次。
            // 例如旧店铺 JSON 里的创建时间可能写成一串毫秒数。
            if (json != null && json.isContainer()) {
                return JSONUtil.toBean(json.toString(), (Type) type, false);
            }
            throw e;
        }
    }

    // Spring 关闭应用时调用。通知线程池在处理完已提交的任务后退出。
    @PreDestroy
    void shutdown() {
        rebuildExecutor.shutdown();
    }
}
