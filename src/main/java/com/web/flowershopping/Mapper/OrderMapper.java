package com.web.flowershopping.Mapper;

import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.MapKey;
import com.web.flowershopping.Entity.Product;
import java.util.Map;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.web.flowershopping.Entity.Order;
import com.web.flowershopping.Entity.OrderItem;
import com.web.flowershopping.Entity.Status;
import com.web.flowershopping.Entity.User;

@Mapper
public interface OrderMapper {
    public List<Order> selectAllOrder(
        @Param("User") User user,
        @Param("Order") Order order,
        @Param("Status") Status status,
        @Param("is_today_order") boolean isTodayOrder
    );

    public int selectOrderCountByProductId(
        @Param("product_id") Integer product_id
    );

    public List<Order> selectOrderByUserId(
        @Param("user_id") Integer user_id,
        @Param("status_id") Integer status_id,
        @Param("order_no") String order_no
    );

    public void changeOrderStatus(
        @Param("status_id") Integer status_id,
        @Param("order_id") Integer order_id
    );

    public void changeOrderStatusByOrderNo(
        @Param("status_id") Integer status_id,
        @Param("order_no") String order_no
    );

    public void changeOrderPayStatusByOrderId(
        @Param("order_id") Integer order_id,
        @Param("status_id") Integer status_id
    );

    @MapKey("productId")
    Map<Integer, Product> selectPrices(@Param("ids") Set<Integer> ids);

    int deductStock(@Param("id") int id, @Param("quantity") int quantity, @Param("price") int price);

    Integer lockOrder(@Param("orderNo") String orderNo, @Param("userId") Integer userId,
                      @Param("unpaidOnly") boolean unpaidOnly);

    List<OrderItem> stockToRestore(@Param("id") int id);

    int restoreStock(@Param("id") int id, @Param("quantity") int quantity);

    public int createOrder(
        @Param("order") Order order,
        @Param("request_no") String requestNo
    );

    public int createOrderItems(
        @Param("orderId") int orderId, @Param("items") List<OrderItem> items
    );

    // 通过订单ID查询订单详情
    public Order selectOrderById(
        @Param("order_id") Integer order_id
    );

    // 通过订单ID查询订单项详情
    public List<OrderItem> selectOrderItemByOrderId(
        @Param("order_id") Integer order_id
    );

    // 通过订单编号查询订单详情
    public Order selectOrderByOrderNo(
        @Param("order_no") String order_no,
        @Param("request_no") String request_no
    );

    public int deleteOrderByOrderNo(
        @Param("order_no") String order_no
    );

    public int deleteOrderItemsByOrderId(
        @Param("order_id") Integer order_id
    );

    public int createRefundRecord(
        @Param("out_refund_no") String out_refund_no,
        @Param("order_no") String order_no,
        @Param("status") Integer status
    );

    public int changeRefundStatusByOrderNo(
        @Param("order_no") String order_no
    );
}
