package com.hmdp.service.impl;

import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;
import com.hmdp.service.IUserService;
import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FollowServiceImplTest {
    @Mock private StringRedisTemplate redis;
    @Mock private SetOperations<String, String> sets;
    @Mock private IUserService userService;
    @InjectMocks private FollowServiceImpl followService;

    @BeforeEach
    void setUp() {
        UserDTO current = new UserDTO();
        current.setId(1L);
        UserHolder.saveUser(current);
        when(redis.opsForSet()).thenReturn(sets);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    void returnsPublicProfileForCommonFollow() {
        when(sets.intersect("follows:1", "follows:2")).thenReturn(Set.of("3"));
        User user = new User().setId(3L).setNickName("小明").setIcon("avatar.png");
        when(userService.listByIds(List.of(3L))).thenReturn(List.of(user));

        UserDTO expected = new UserDTO();
        expected.setId(3L);
        expected.setNickName("小明");
        expected.setIcon("avatar.png");
        assertThat(followService.followCommons(2L).getData()).isEqualTo(List.of(expected));
    }

    @Test
    void skipsDatabaseWhenIntersectionIsEmpty() {
        when(sets.intersect("follows:1", "follows:2")).thenReturn(Set.of());
        assertThat(followService.followCommons(2L).getData()).isEqualTo(List.of());
        verifyNoInteractions(userService);
    }
}
