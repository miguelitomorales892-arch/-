# Spring Boot 4.0.9 迁移改动清单

本次迁移涉及 Maven 依赖、本地连接配置、25 个业务 Java 文件的导入路径和 1 个启动测试。

## Maven 依赖

版本和依赖声明见 [pom.xml](pom.xml)。

| 项目 | 升级前 | 升级后 |
| --- | --- | --- |
| Spring Boot | `2.3.12.RELEASE` | `4.0.9` |
| Java | `1.8` | `21` |
| Spring MVC | `spring-boot-starter-web` | `spring-boot-starter-webmvc` |
| MySQL 驱动 | `mysql:mysql-connector-java:5.1.47` | `com.mysql:mysql-connector-j`，Boot 管理为 `9.7.0` |
| MyBatis-Plus | `mybatis-plus-boot-starter:3.4.3` | `mybatis-plus-spring-boot4-starter:3.5.17` |
| MyBatis 分页 | 分页组件随原依赖提供 | 单独声明 `mybatis-plus-jsqlparser:3.5.17`，供 `PaginationInnerInterceptor` 使用 |
| Hutool | `hutool-all:5.7.17` | `hutool-core:5.8.48`，涵盖项目使用的字符串、随机数和文件工具 |

## 本地运行配置

配置位于 [application.yml](src/main/resources/application.yml)。

- **MySQL** 移除旧驱动类和 `useSSL=false` 参数。Spring Boot 按 JDBC URL 自动选择驱动，Connector/J 采用默认 TLS 策略。使用本机 `hmdp` 数据库，可通过 `MYSQL_PASSWORD` 覆盖开发密码。
- **Redis** 将 `spring.redis` 迁移到 `spring.data.redis`，Lettuce 连接池配置随之移动。默认地址改为本机 `127.0.0.1:6379`，Memurai 密码通过 `REDIS_PASSWORD` 传入。
- **JSON** 修正 `default-property-inclusion: non_null` 的注释，说明序列化时会省略值为 `null` 的字段。

## Java 导入路径

### Jakarta API

将 `javax.annotation.Resource` 换成 `jakarta.annotation.Resource`，涉及以下 6 个文件。

- [BlogController.java](src/main/java/com/hmdp/controller/BlogController.java)
- [ShopController.java](src/main/java/com/hmdp/controller/ShopController.java)
- [ShopTypeController.java](src/main/java/com/hmdp/controller/ShopTypeController.java)
- [UserController.java](src/main/java/com/hmdp/controller/UserController.java) 同时将 `javax.servlet.http.HttpSession` 换成 `jakarta.servlet.http.HttpSession`
- [VoucherController.java](src/main/java/com/hmdp/controller/VoucherController.java)
- [VoucherServiceImpl.java](src/main/java/com/hmdp/service/impl/VoucherServiceImpl.java)

### MyBatis-Plus Service API

将 `IService` 的导入从 `com.baomidou.mybatisplus.extension.service` 改为 `com.baomidou.mybatisplus.spring.service`，将 `ServiceImpl` 的导入从 `com.baomidou.mybatisplus.extension.service.impl` 改为 `com.baomidou.mybatisplus.spring.service.impl`。

| 服务接口 | 实现类 |
| --- | --- |
| [IBlogCommentsService.java](src/main/java/com/hmdp/service/IBlogCommentsService.java) | [BlogCommentsServiceImpl.java](src/main/java/com/hmdp/service/impl/BlogCommentsServiceImpl.java) |
| [IBlogService.java](src/main/java/com/hmdp/service/IBlogService.java) | [BlogServiceImpl.java](src/main/java/com/hmdp/service/impl/BlogServiceImpl.java) |
| [IFollowService.java](src/main/java/com/hmdp/service/IFollowService.java) | [FollowServiceImpl.java](src/main/java/com/hmdp/service/impl/FollowServiceImpl.java) |
| [ISeckillVoucherService.java](src/main/java/com/hmdp/service/ISeckillVoucherService.java) | [SeckillVoucherServiceImpl.java](src/main/java/com/hmdp/service/impl/SeckillVoucherServiceImpl.java) |
| [IShopService.java](src/main/java/com/hmdp/service/IShopService.java) | [ShopServiceImpl.java](src/main/java/com/hmdp/service/impl/ShopServiceImpl.java) |
| [IShopTypeService.java](src/main/java/com/hmdp/service/IShopTypeService.java) | [ShopTypeServiceImpl.java](src/main/java/com/hmdp/service/impl/ShopTypeServiceImpl.java) |
| [IUserInfoService.java](src/main/java/com/hmdp/service/IUserInfoService.java) | [UserInfoServiceImpl.java](src/main/java/com/hmdp/service/impl/UserInfoServiceImpl.java) |
| [IUserService.java](src/main/java/com/hmdp/service/IUserService.java) | [UserServiceImpl.java](src/main/java/com/hmdp/service/impl/UserServiceImpl.java) |
| [IVoucherOrderService.java](src/main/java/com/hmdp/service/IVoucherOrderService.java) | [VoucherOrderServiceImpl.java](src/main/java/com/hmdp/service/impl/VoucherOrderServiceImpl.java) |
| [IVoucherService.java](src/main/java/com/hmdp/service/IVoucherService.java) | [VoucherServiceImpl.java](src/main/java/com/hmdp/service/impl/VoucherServiceImpl.java) |

## 启动测试

[HmDianPingApplicationTests.java](src/test/java/com/hmdp/HmDianPingApplicationTests.java) 新增 `contextLoads()`，由 JUnit 检查 Spring 应用上下文能否启动。可用 `mvn verify` 运行。迁移验证还覆盖了打包 JAR 的店铺分页和优惠券查询，以及 Spring Redis 对本机 Memurai 的 `PING`。
