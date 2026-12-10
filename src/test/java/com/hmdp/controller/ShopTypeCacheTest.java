package com.hmdp.controller;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.hmdp.entity.ShopType;
import com.hmdp.mapper.ShopTypeMapper;
import com.hmdp.service.impl.ShopTypeServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ShopTypeCacheTest {
    @Test
    void cachesTheSortedListAndServesItWithoutQueryingTheDatabaseAgain() {
        String cacheKey = "cache:shop-type:list";
        List<ShopType> sortedTypes = List.of(
                new ShopType().setId(5L).setName("美食").setIcon("/food.png").setSort(1),
                new ShopType().setId(2L).setName("KTV").setIcon("/ktv.png").setSort(3));

        ShopTypeMapper mapper = mock(ShopTypeMapper.class);
        when(mapper.selectList(any())).thenReturn(sortedTypes);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        AtomicReference<String> cachedJson = new AtomicReference<>();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(cacheKey)).thenAnswer(invocation -> cachedJson.get());
        doAnswer(invocation -> {
            cachedJson.set(invocation.getArgument(1));
            return null;
        }).when(values).set(eq(cacheKey), anyString(), eq(30L), eq(TimeUnit.MINUTES));

        ShopTypeServiceImpl service = new ShopTypeServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ShopTypeController controller = new ShopTypeController();
        ReflectionTestUtils.setField(controller, "typeService", service);

        assertThat(controller.queryTypeList().getData()).isEqualTo(sortedTypes);
        assertThat(cachedJson.get()).as("cached shop types").startsWith("[");
        assertThat(controller.queryTypeList().getData()).isEqualTo(sortedTypes);

        ArgumentCaptor<Wrapper<ShopType>> query = ArgumentCaptor.captor();
        verify(mapper).selectList(query.capture());
        assertThat(query.getValue().getSqlSegment()).isEqualToIgnoringWhitespace("ORDER BY sort ASC");
    }
}
