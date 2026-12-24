package com.example.taketoday.orderhistory;

import com.example.taketoday.common.CurrentUserService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.UUID;

@Controller
public class OrderHistoryController {

    private final OrderHistoryService orders;
    private final CurrentUserService currentUser;

    public OrderHistoryController(OrderHistoryService orders, CurrentUserService currentUser) {
        this.orders = orders;
        this.currentUser = currentUser;
    }

    @GetMapping("/orders")
    public String customerOrders(@RequestParam(defaultValue = "0") int page, Model model) {
        UUID customer = currentUser.require().getId();
        model.addAttribute("currentOrders", orders.currentCustomerOrders(customer));
        fill(model, "completedOrders", orders.completedCustomerOrders(customer, Math.max(0, page)));
        return "orders/list";
    }

    @GetMapping("/staff/orders")
    public String staffOrders(@RequestParam(defaultValue = "0") int page, Model model) {
        fill(model, "orders", orders.staffOrders(currentUser.require().getId(), Math.max(0, page)));
        return "orders/staff-list";
    }

    private static void fill(Model model, String name, OrderHistoryService.Page page) {
        model.addAttribute(name, page.orders());
        model.addAttribute("page", page.number());
        model.addAttribute("hasNext", page.hasNext());
    }
}
