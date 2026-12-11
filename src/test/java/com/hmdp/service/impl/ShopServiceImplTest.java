package com.hmdp.service.impl;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.utils.RedisData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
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
    private static final String LOCK_KEY = "lock:shop:1";
    private static final String SHOP_JSON = "{\"id\":1,\"name\":\"火锅店\"}";

    private final ShopMapper mapper = mock(ShopMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final ShopServiceImpl service = new ShopServiceImpl();

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(eq(LOCK_KEY), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(true);
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
    }

    @Test
    void cachesShopDetailsForThirtyMinutesOnCacheMiss() {
        Shop shop = new Shop().setId(SHOP_ID).setName("火锅店");
        when(mapper.selectById(SHOP_ID)).thenReturn(shop);

        assertThat(service.queryWithMutex(SHOP_ID)).isEqualTo(shop);
        verify(values).set(eq(CACHE_KEY), anyString(), eq(30L), eq(TimeUnit.MINUTES));
    }

    @Test
    void leavesLockAloneWhenRetryHitsCacheAfterFailedAcquisition() {
        when(values.get(CACHE_KEY)).thenReturn(null, SHOP_JSON);
        when(values.setIfAbsent(eq(LOCK_KEY), anyString(), anyLong(), any(TimeUnit.class)))
                .thenReturn(false);

        assertThat(service.queryWithMutex(SHOP_ID)).isEqualTo(new Shop().setId(SHOP_ID).setName("火锅店"));
        verify(redis, never()).delete(LOCK_KEY);
    }

    @Test
    void usesShopCachedBeforeLockAcquisitionWithoutQueryingDatabase() {
        when(values.get(CACHE_KEY)).thenReturn(null, SHOP_JSON);

        assertThat(service.queryWithMutex(SHOP_ID)).isEqualTo(new Shop().setId(SHOP_ID).setName("火锅店"));
        verifyNoInteractions(mapper);
        verify(redis).delete(LOCK_KEY);
    }

    @Test
    void usesMissingShopMarkerFoundAfterLockAcquisitionWithoutQueryingDatabase() {
        when(values.get(CACHE_KEY)).thenReturn(null, "");

        assertThat(service.queryWithMutex(SHOP_ID)).isNull();
        verifyNoInteractions(mapper);
        verify(redis).delete(LOCK_KEY);
    }

    @Test
    void initializesLogicalCacheWhenTheShopIsQueriedWithoutACachedValue() {
        Shop shop = new Shop().setId(SHOP_ID).setName("火锅店");
        when(mapper.selectById(SHOP_ID)).thenReturn(shop);

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(shop);

        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(CACHE_KEY), written.capture());
        RedisData cached = JSONUtil.toBean(written.getValue(), RedisData.class);
        assertThat(cached.getExpireTime()).isAfter(LocalDateTime.now());
        assertThat(JSONUtil.toBean((JSONObject) cached.getData(), Shop.class)).isEqualTo(shop);
        verify(redis).delete(LOCK_KEY);
    }

    @Test
    void readsUnexpiredLogicalCacheFromTheShopQuery() {
        Shop shop = new Shop().setId(SHOP_ID).setName("火锅店");
        RedisData cached = new RedisData();
        cached.setData(shop);
        cached.setExpireTime(LocalDateTime.now().plusMinutes(1));
        when(values.get(CACHE_KEY)).thenReturn(JSONUtil.toJsonStr(cached));

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(shop);
        verifyNoInteractions(mapper);
    }

    @Test
    void returnsTheLegacyShopThenReplacesItWithLogicalCache() {
        Shop latestShop = new Shop().setId(SHOP_ID).setName("火锅店新店名");
        when(values.get(CACHE_KEY)).thenReturn(SHOP_JSON);
        when(mapper.selectById(SHOP_ID)).thenReturn(latestShop);

        assertThat(service.queryById(SHOP_ID).getData()).isEqualTo(new Shop().setId(SHOP_ID).setName("火锅店"));

        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(values, timeout(2000)).set(eq(CACHE_KEY), written.capture());
        RedisData cached = JSONUtil.toBean(written.getValue(), RedisData.class);
        assertThat(cached.getExpireTime()).isAfter(LocalDateTime.now());
        assertThat(JSONUtil.toBean((JSONObject) cached.getData(), Shop.class)).isEqualTo(latestShop);
        verify(redis, timeout(2000)).delete(LOCK_KEY);
    }

    @Test
    void writesATemporaryEmptyMarkerWhenTheShopDoesNotExist() {
        assertThat(service.queryById(SHOP_ID).getSuccess()).isFalse();

        verify(values).set(CACHE_KEY, "", 2L, TimeUnit.MINUTES);
        verify(redis).delete(LOCK_KEY);
    }
}
