package com.web.flowershopping.member.restAPI;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import com.web.flowershopping.Entity.Result;
import com.web.flowershopping.Entity.User;
import com.web.flowershopping.Service.OrderService;
import com.web.flowershopping.common.Exception.ParamException;

import static org.junit.jupiter.api.Assertions.*;

class OrdersTest {
    @Test
    void usesSessionOwnerAndRejectsInvalidQuantitiesBeforeService() {
        var controller = new Orders();
        var calls = new AtomicInteger();
        controller.orderService = (OrderService) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{OrderService.class}, (proxy, method, args) -> {
                    assertEquals("createOrder", method.getName());
                    assertEquals(42, args[4]);
                    calls.incrementAndGet();
                    return new Result();
                });
        var request = new MockHttpServletRequest();
        User user = new User();
        user.setUser_id(42);
        request.getSession().setAttribute("user_id", user);
        request.getSession().setAttribute("token", "session");
        request.addHeader("token", "session");
        controller.createOrder(request, Map.of("user_id", 99, "delivery_type_id", 1,
                "delivery_date", "2026-12-31 10:00:00", "product_info_array", List.of(
                        Map.of("productId", 1, "quantity", 2, "cardId", 1, "is_anonymous", 0))));
        for (Object qty : List.of(-1, 0, 0.5, "1", Long.MAX_VALUE)) {
            assertThrows(ParamException.class, () -> controller.createOrder(request, Map.of(
                    "product_info_array", List.of(Map.of("productId", 1, "quantity", qty)))));
        }
        assertEquals(1, calls.get());
    }
}
