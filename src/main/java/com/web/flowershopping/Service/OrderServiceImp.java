package com.web.flowershopping.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import com.web.flowershopping.Entity.Product;
import org.springframework.dao.DuplicateKeyException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.web.flowershopping.Entity.DeliveryAddress;
import com.web.flowershopping.Entity.Discount;
import com.web.flowershopping.Entity.Order;
import com.web.flowershopping.Entity.OrderItem;
import com.web.flowershopping.Entity.Result;
import com.web.flowershopping.Entity.Status;
import com.web.flowershopping.Entity.User;
import com.web.flowershopping.Entity.deliveryType;
import com.web.flowershopping.Mapper.DiscountMapper;
import com.web.flowershopping.Mapper.OrderMapper;
import com.web.flowershopping.Mapper.ShoppingCartMapper;
import com.web.flowershopping.Mapper.UserLoginMapper;
import com.web.flowershopping.common.GaoDe;
import com.web.flowershopping.common.RabbitMQService;
import com.web.flowershopping.common.WeChat;
import com.web.flowershopping.common.getImagePath;
import com.web.flowershopping.common.Exception.ParamException;
import com.wechat.pay.java.service.payments.jsapi.JsapiServiceExtension;
import com.wechat.pay.java.service.payments.jsapi.model.Amount;
import com.wechat.pay.java.service.payments.jsapi.model.Payer;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayRequest;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayWithRequestPaymentResponse;

import jakarta.annotation.Resource;

@Service
public class OrderServiceImp implements OrderService{
    @Resource
    OrderMapper orderMapper;
    @Resource
    UserLoginMapper userLoginMapper;
    @Resource
    GaoDe gaoDe;
    @Resource
    ShoppingCartMapper shoppingCartMapper;
    @Resource
    getImagePath getImagePath;
    @Resource
    RabbitMQService rabbitMQService;
    @Resource
    DiscountMapper discountMapper;
    @Autowired
    WeChat getwechatopenid;
    @Value("${wechat.appid}")
    private String appid;
    @Value("${wechat.MerchantId}")
    private String MerchantId;

    @Resource
    ProductListCache productLists;
    @Resource
    OrderCancellation cancellation;

    @Override
    public Result selectAllOrder(String searchString,Integer status_id,boolean is_today_order) {
        String order_no_res = "^\\d{18}$";
        User user = new User();
        Order order =  new Order();
        if(searchString != null){
            // 通过正则表达式确认输入内容
            if(searchString.matches("^1[3-9]\\d{9}$")){
                user.setTel(searchString);
            }else if(searchString.matches(order_no_res)){
                order.setOrder_no(searchString);
            }else{
                user.setNickName(searchString);
            }
        }
        Status status = new Status();
        status.setStatusId(status_id);
        List<Order> orderInfoResult = orderMapper.selectAllOrder(user, order, status,is_today_order);
        for(int i = 0;i<orderInfoResult.size();i++){
            Order currentOrder = orderInfoResult.get(i);
            for(int j = 0;j<currentOrder.getOrder_items().size();j++){
                OrderItem currentOrderItem = currentOrder.getOrder_items().get(j);
                // 图片置换
                String imagePath = getImagePath.previewUrl(currentOrderItem.getAttachedFilePath());
                currentOrderItem.setAttachedFilePath(imagePath);
            }
        }
        Result result = new Result();
        result.setData(orderInfoResult);
        result.setStatus(200);
        return result;
    }

    @Override
    @Transactional
    public Result changeOrderStatus(Integer status_id, Integer order_id) {
        Result result = new Result();
        // 普通发货
        if(status_id==2){
            orderMapper.changeOrderStatus(status_id, order_id);
            result.setStatus(200);
        }else if(status_id==3){
            // 处理售后（不知道具体式样，暂时不实装）
        }else{
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status_id参数非法");
        }
        return result;
    }

    @Transactional
    @Override
    public Result createOrder(List<OrderItem> product_info_array, Integer delivery_type_id, Integer delivery_address_id,
            LocalDateTime delivery_date, Integer user_id, String requestNo) {
        if (product_info_array == null || product_info_array.isEmpty()) {
            throw new ParamException("订单不能为空");
        }
        if (Integer.valueOf(2).equals(delivery_type_id)) {
            DeliveryAddress address = delivery_address_id == null ? null
                    : userLoginMapper.selectDeliveryAddressById(delivery_address_id);
            if (address == null || !user_id.equals(address.getUser_id())) {
                throw new ParamException("配送地址无效");
            }
        } else if (Integer.valueOf(1).equals(delivery_type_id)) {
            delivery_address_id = null;
        } else {
            throw new ParamException("配送方式无效");
        }

        // 同一商品可配不同贺卡。合并库存数量，并按商品 ID 顺序加锁。
        Map<Integer, Integer> quantities = new TreeMap<>();
        int total = 0;
        Map<Integer, Product> prices;
        try {
            for (OrderItem line : product_info_array) {
                if (line == null || line.getProduct() == null || line.getProduct().getProductId() == null
                        || line.getProduct().getProductId() <= 0 || line.getQuantity() == null || line.getQuantity() <= 0) {
                    throw new ParamException("商品和数量必须为正整数");
                }
                quantities.merge(line.getProduct().getProductId(), line.getQuantity(), Math::addExact);
            }
            prices = orderMapper.selectPrices(quantities.keySet());
            for (var entry : quantities.entrySet()) {
                Product product = prices.get(entry.getKey());
                if (product == null || product.getAmount() == null || product.getAmount() < 0) {
                    throw new ParamException("商品不存在或已下架");
                }
                total = Math.addExact(total, Math.multiplyExact(product.getAmount(), entry.getValue()));
            }
        } catch (ArithmeticException e) {
            throw new ParamException("商品数量或金额超出范围");
        }
        double total_amount_double = total;
        LocalDateTime now = LocalDateTime.now();
        // 实现预约折扣活动,重新计算total_amount
        // 2026-08-11 将最新开发的折扣功能集成到购物车总金额计算中
        // 查询所有有效的折扣信息
        List<Discount> discountList = discountMapper.selectDiscountListWithScope(1);
        for(Discount discount : discountList){
            // 判断折扣是否在有效期内
            LocalDateTime startTime = discount.getStart_date();
            LocalDateTime endTime = discount.getEnd_date();
            if(startTime == null || endTime == null){
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "折扣的开始时间或结束时间为空");
            }
            if(now.isBefore(startTime) || now.isAfter(endTime)){
                continue;
            }
            
            Integer discountTypeId = discount.getDiscountType().getDiscount_type_id();
            if(discountTypeId == 1){
                // 全场打折折扣
                double discountRate = discount.getDiscount_rate();
                total_amount_double = (total_amount_double * (discountRate / 10));
            }else if(discountTypeId == 2){
                // 满减折扣
                double thresholdAmount = discount.getThreshold_amount();
                double reductionAmount = discount.getReduction_amount();
                if(total_amount_double >= thresholdAmount){
                    total_amount_double -= reductionAmount;
                }
            }else if(discountTypeId == 3){
                // 预约折扣
                LocalDate booking_date = discount.getBooking_time().toLocalDate();
                LocalDate delivery_date_change = delivery_date.toLocalDate();
                if (!delivery_date_change.equals(booking_date)) {
                    continue;
                }
                Integer advanceDays = discount.getAdvance_days();
                LocalDate nowDate = LocalDate.now();
                LocalDate earliestBookingDate = nowDate.plusDays(advanceDays);
                if(booking_date.isAfter(earliestBookingDate)){
                    double discountRate = discount.getDiscount_rate();
                    total_amount_double = (total_amount_double * (discountRate / 10));
                }
            }

        }
        // 将金额转换为整数，避免浮点数计算误差
        if (!Double.isFinite(total_amount_double) || total_amount_double < 0
                || Math.round(total_amount_double) > Integer.MAX_VALUE / 100) {
            throw new ParamException("订单金额超出支付范围");
        }
        int total_amount_int = (int) Math.round(total_amount_double);
        // 订单创建逻辑
        //创建订单号
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

        String time = now.format(formatter);
        String order_no = time + String.format("%04d", user_id);
        Order order = new Order();
        User user = new User();
        deliveryType deliveryType = new deliveryType();
        DeliveryAddress deliveryAddress = new DeliveryAddress();
        deliveryType.setDelivery_type_id(delivery_type_id);
        user.setUser_id(user_id);
        order.setOrder_no(order_no);
        order.setUser(user);
        order.setTotal_amount(total_amount_int);
        order.setDeliverytype(deliveryType);
        deliveryAddress.setDelivery_address_id(delivery_address_id);
        order.setDeliveryAddress(deliveryAddress);
        order.setCreate_time(LocalDateTime.now());
        order.setDelivery_date(delivery_date);
        // 依赖 order_no 和 requestNo 的唯一索引，避免先查再插的竞争窗口。
        try {
            if (orderMapper.createOrder(order, requestNo) != 1) {
                throw new ParamException("订单创建失败");
            }
        } catch (DuplicateKeyException e) {
            throw new ParamException("订单已提交，请勿重复下单");
        }
        final int orderId = order.getOrder_id();
        for (var entry : quantities.entrySet()) {
            int id = entry.getKey();
            if (orderMapper.deductStock(id, entry.getValue(), prices.get(id).getAmount()) != 1) {
                throw new ParamException("库存不足或商品信息已变更，请刷新后重试");
            }
        }
        if (orderMapper.createOrderItems(orderId, product_info_array) != product_info_array.size()) {
            throw new ParamException("订单项创建失败");
        }
        shoppingCartMapper.deleteCartItems(user_id, quantities.keySet());
        Order selectedOrder = orderMapper.selectOrderById(orderId);
        productLists.invalidateAfterCommit();
        Result result = new Result();
        result.setStatus(200);
        result.setData(selectedOrder);
        // 订单创建成功后发送3分钟的延迟消息到RabbitMQ，消费者收到消息后检查订单是否支付，如果未支付则取消订单并恢复库存
        rabbitMQService.sendMessage(order_no);
        return result;
    }

    // 支付接口
    @Override
    public Result pay(String order_no, Integer total_amount, String openId, int userId) {
        // 乐观锁查询订单信息，确认订单状态和金额
        Order order = orderMapper.selectOrderByOrderNo(order_no,null);
        // 根据用户id获取openid（微信支付需要）
        if (order == null || order.getUser().getUser_id() != userId) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "订单不存在");
        }
        if(order.getTotal_amount() != total_amount){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "支付金额与订单金额不匹配");
        }
        if(order.getStatus().getStatusId() != 0){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "订单状态不合法，无法支付");
        }
        JsapiServiceExtension jsapiServiceExtension = getwechatopenid.prepayWithRequestPayment(order_no, total_amount, openId);
        PrepayRequest prepayRequest = new PrepayRequest();
        prepayRequest.setAppid(appid);
        prepayRequest.setMchid(MerchantId);
        prepayRequest.setDescription("订单支付");
        prepayRequest.setOutTradeNo(order_no);
        prepayRequest.setNotifyUrl("https://api.tshyshopping.cn/pay/notify");
        Amount amount = new Amount();
        amount.setTotal(total_amount*100);
        prepayRequest.setAmount(amount);

        Payer payer = new Payer();
        payer.setOpenid(openId);
        prepayRequest.setPayer(payer);

        PrepayWithRequestPaymentResponse prepayResponse = jsapiServiceExtension.prepayWithRequestPayment(prepayRequest);
        
        // 调用支付接口（暂时没有接口，所以先这样）
        Map<String, Object> paymentResult = new HashMap<>();
        paymentResult.put("appId", prepayResponse.getAppId());
        paymentResult.put("timeStamp", prepayResponse.getTimeStamp());
        paymentResult.put("nonceStr", prepayResponse.getNonceStr());
        paymentResult.put("package", prepayResponse.getPackageVal());
        paymentResult.put("signType", prepayResponse.getSignType());
        paymentResult.put("paySign", prepayResponse.getPaySign());
        Result result = new Result();
        result.setStatus(200);
        result.setData(paymentResult);
        return result;
    }

    @Override
    @Transactional
    public Result changeOrderPayStatus(String order_no, Integer status_id) {
        // 和超时取消锁同一订单，避免已删除的订单被误报为支付成功。
        Integer id = orderMapper.lockOrder(order_no, null, false);
        Result result = new Result();
        if (id == null) {
            result.setStatus(404);
            return result;
        }
        orderMapper.changeOrderPayStatusByOrderId(id, 1);
        result.setStatus(200);
        return result;
    }

    @Override
    public Result selectOrderByUserId(Integer user_id, Integer status_id, String order_no) {
        // TODO Auto-generated method stub
        List<Order> orderInfoResult = orderMapper.selectOrderByUserId(user_id, status_id, order_no);
        for(Order order : orderInfoResult){
            for(OrderItem orderItem : order.getOrder_items()){
                // 图片置换
                String imagePath = getImagePath.previewUrl(orderItem.getAttachedFilePath());
                orderItem.setAttachedFilePath(imagePath);
            }
        }
        Result result = new Result();
        result.setData(orderInfoResult);
        result.setStatus(200);
        return result;
    }

    @Transactional
    @Override
    public Result changeOrderStatusByOrderNo(Integer status_id, String order_no, int userId) {
        // 获取订单信息
        Order order = orderMapper.selectOrderByOrderNo(order_no,null);
        if (order == null || order.getUser().getUser_id() != userId) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "订单不存在");
        }
        if(order.getStatus().getStatusId() == status_id){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "订单已处于该状态");
        }
        if(status_id==3 && order.getStatus().getStatusId() != 2){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "订单状态不合法，无法确认收货");
        }
        if(status_id != 3){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "订单状态不合法，无法更新订单状态");
        }
        // 根据status_id执行不同的操作
        orderMapper.changeOrderStatusByOrderNo(status_id, order_no);
        Order updatedOrder = orderMapper.selectOrderByOrderNo(order_no,null);
        for(OrderItem orderItem : updatedOrder.getOrder_items()){
            // 图片置换
            String imagePath = getImagePath.previewUrl(orderItem.getAttachedFilePath());
            orderItem.setAttachedFilePath(imagePath);
        }
        Result result = new Result();
        result.setStatus(200);
        result.setData(updatedOrder);
        return result;
    }

    @Override
    public Result getDeliveryInfoByGaoDe(Integer delivery_address_id) {
        // TODO Auto-generated method stub
        // 根据delivery_address_id获取地址信息
        DeliveryAddress deliveryAddress = userLoginMapper.selectDeliveryAddressById(delivery_address_id);
        if(deliveryAddress == null){
            throw new ParamException("配送地址不存在");
        }
        String address = deliveryAddress.getDelivery_address();
        Map<String, Integer> deliveryInfo = gaoDe.getAddress(address);
        Result result = new Result();
        result.setStatus(200);
        result.setData(deliveryInfo);
        return result;
    }

    @Override
    public Result deleteOrderByOrderNo(String order_no, int userId) {
        cancellation.cancelUnpaid(order_no, userId);
        Result result = new Result();
        result.setStatus(204);
        result.setMsg("订单删除成功");
        return result;
    }
}
