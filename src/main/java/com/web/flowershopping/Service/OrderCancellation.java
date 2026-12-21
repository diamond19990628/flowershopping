package com.web.flowershopping.Service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.web.flowershopping.Entity.OrderItem;
import com.web.flowershopping.Mapper.OrderMapper;
import com.web.flowershopping.common.Exception.ParamException;

@Service
public class OrderCancellation {
    private final OrderMapper orders;
    private final ProductListCache products;

    public OrderCancellation(OrderMapper orders, ProductListCache products) {
        this.orders = orders;
        this.products = products;
    }

    @Transactional
    public void cancelUnpaid(String orderNo, Integer userId) {
        // 超时消息无用户上下文，手动取消只允许操作本人的未支付订单。
        Integer id = orders.lockOrder(orderNo, userId, true);
        if (id != null) {
            restoreAndRemove(orderNo, id);
        } else if (userId != null) {
            throw new ParamException("订单不存在或已无法取消");
        }
    }

    @Transactional
    public void refundSucceeded(String orderNo, String refundNo) {
        Integer id = orders.lockOrder(orderNo, null, false);
        if (id != null) restoreAndRemove(orderNo, id);
        orders.createRefundRecord(refundNo, orderNo, 1);
    }

    private void restoreAndRemove(String orderNo, int id) {
        for (OrderItem item : orders.stockToRestore(id)) {
            if (orders.restoreStock(item.getProduct().getProductId(), item.getQuantity()) != 1) {
                throw new IllegalStateException("库存回补失败");
            }
        }
        orders.deleteOrderItemsByOrderId(id);
        if (orders.deleteOrderByOrderNo(orderNo) != 1) {
            throw new IllegalStateException("订单删除失败");
        }
        products.invalidateAfterCommit();
    }
}
