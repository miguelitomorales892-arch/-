package com.hmdp.service.impl;

import cn.hutool.json.JSONUtil;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ShopServiceImplTest {
    private static final long SHOP_ID = 1L;
    private static final String CACHE_KEY = "cache:shop:1";
    private static final String LOCK_KEY = "lock:cache:" + CACHE_KEY;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final ShopMapper mapper = mock(ShopMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final CacheClient cacheClient = new CacheClient(redis, jsonMapper);
    private final ShopServiceImpl service = new ShopServiceImpl(cacheClient, redis);

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(eq(LOCK_KEY), anyString(), any(Duration.class))).thenReturn(true);
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
    }

    @AfterEach
    void stopBackgroundWorkers() {
        ReflectionTestUtils.invokeMethod(cacheClient, "shutdown");
    }

    @Test
    void leavesLockAloneWhenRetryHitsCacheAfterFailedAcquisition() {
        Shop shop = new Shop().setId(SHOP_ID).setName("火锅店");
        when(values.get(CACHE_KEY)).thenReturn(null, oldLogicalCache(shop));
        when(values.setIfAbsent(eq(LOCK_KEY), anyString(), any(Duration.class))).thenReturn(false);

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(shop);
        verifyNoInteractions(mapper);
        verify(redis, never()).execute(any(), eq(List.of(LOCK_KEY)), anyString());
    }

    @Test
    void usesShopCachedBeforeLockAcquisitionWithoutQueryingDatabase() {
        Shop shop = new Shop().setId(SHOP_ID).setName("火锅店");
        when(values.get(CACHE_KEY)).thenReturn(null, oldLogicalCache(shop));

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(shop);
        verifyNoInteractions(mapper);
        verify(redis).execute(any(), eq(List.of(LOCK_KEY)), anyString());
    }

    @Test
    void usesMissingShopMarkerFoundAfterLockAcquisitionWithoutQueryingDatabase() {
        when(values.get(CACHE_KEY)).thenReturn(null, "");

        assertThat(service.queryById(SHOP_ID).getSuccess()).isFalse();
        verifyNoInteractions(mapper);
        verify(redis).execute(any(), eq(List.of(LOCK_KEY)), anyString());
    }

    @Test
    void initializesLogicalCacheWhenTheShopIsQueriedWithoutACachedValue() {
        Shop shop = new Shop().setId(SHOP_ID).setName("火锅店");
        when(mapper.selectById(SHOP_ID)).thenReturn(shop);

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(shop);

        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(CACHE_KEY), written.capture());
        JsonNode cached = jsonMapper.readTree(written.getValue());
        LocalDateTime now = LocalDateTime.now();
        assertThat(jsonMapper.treeToValue(cached.get("expireTime"), LocalDateTime.class))
                .isBetween(now, now.plusSeconds(20));
        assertThat(jsonMapper.treeToValue(cached.get("data"), Shop.class)).isEqualTo(shop);
        verify(redis).execute(any(), eq(List.of(LOCK_KEY)), anyString());
    }

    @Test
    void readsUnexpiredLogicalCacheFromTheShopQuery() {
        Shop shop = new Shop().setId(SHOP_ID).setName("火锅店");
        when(values.get(CACHE_KEY)).thenReturn(oldLogicalCache(shop));

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(shop);
        verifyNoInteractions(mapper);
    }

    @Test
    void returnsTheLegacyShopThenReplacesItWithLogicalCache() {
        Shop oldShop = new Shop().setId(SHOP_ID).setName("火锅店")
                .setCreateTime(LocalDateTime.of(2021, 12, 22, 10, 0));
        Shop latestShop = new Shop().setId(SHOP_ID).setName("火锅店新店名");
        when(values.get(CACHE_KEY)).thenReturn(JSONUtil.toJsonStr(oldShop));
        when(mapper.selectById(SHOP_ID)).thenReturn(latestShop);

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(oldShop);

        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(values, timeout(2000)).set(eq(CACHE_KEY), written.capture());
        JsonNode cached = jsonMapper.readTree(written.getValue());
        assertThat(jsonMapper.treeToValue(cached.get("expireTime"), LocalDateTime.class))
                .isAfter(LocalDateTime.now());
        assertThat(jsonMapper.treeToValue(cached.get("data"), Shop.class)).isEqualTo(latestShop);
        verify(redis, timeout(2000)).execute(any(), eq(List.of(LOCK_KEY)), anyString());
    }

    @Test
    void writesATemporaryEmptyMarkerWhenTheShopDoesNotExist() {
        assertThat(service.queryById(SHOP_ID).getSuccess()).isFalse();

        verify(values).set(CACHE_KEY, "", 2L, TimeUnit.MINUTES);
        verify(redis).execute(any(), eq(List.of(LOCK_KEY)), anyString());
    }

    private String oldLogicalCache(Shop shop) {
        RedisData cached = new RedisData();
        cached.setData(shop);
        cached.setExpireTime(LocalDateTime.now().plusMinutes(1));
        return JSONUtil.toJsonStr(cached);
    }
}
