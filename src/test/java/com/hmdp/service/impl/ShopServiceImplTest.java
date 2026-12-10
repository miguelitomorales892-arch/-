package com.hmdp.service.impl;

import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ShopServiceImplTest {
    @Test
    void cachesShopDetailsForThirtyMinutesOnCacheMiss() {
        Shop shop = new Shop().setId(1L).setName("火锅店");
        ShopMapper mapper = mock(ShopMapper.class);
        when(mapper.selectById(1L)).thenReturn(shop);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);

        ShopServiceImpl service = new ShopServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);

        assertThat(service.queryById(1L).getData()).isEqualTo(shop);
        verify(values).set(eq("cache:shop:1"), anyString(), eq(30L), eq(TimeUnit.MINUTES));
    }
}
