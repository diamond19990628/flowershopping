package com.web.flowershopping.member.restAPI;

import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.web.flowershopping.Service.OrderCancellation;
import com.web.flowershopping.Service.OrderService;
import jakarta.annotation.Resource;

@RestController
class TestPaymentCallbacks {
    @Resource
    OrderService orderService;
    @Resource
    OrderCancellation cancellation;

    // 测试接口，模拟微信支付回调
    @PostMapping("/test/pay/notify")
    public String postMethodName(@RequestBody Map<String, Object> body) {
        //TODO: process POST request
        String order_no = (String) body.get("order_no_test");
        orderService.changeOrderPayStatus(order_no, 1);
        return "success";
    }

    @PostMapping("/test/refund/notify")
    public String refund(@RequestBody Map<String, Object> body) {
        String orderNo = (String) body.get("order_no");
        cancellation.refundSucceeded(orderNo, "test-" + orderNo);
        return "success";
    }
}
