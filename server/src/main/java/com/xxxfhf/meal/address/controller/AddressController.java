package com.xxxfhf.meal.address.controller;

import com.xxxfhf.meal.address.domain.Address;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户自己的地址（用户端）。
 *
 * 没有 delete：地址的增删由商家掌握，用户只能新增与修改，
 * 且两者都落 `pending` 等商家确认 —— 避免用户把商家录好的配送地址改乱或删掉。
 *
 * 读写分开守：**看**只要求已准入（待审核用户也能看自己已有的地址），
 * **写**要求已审核通过 —— 否则待审核的人填完地址、商家还抽空确认了，最后下单才被拒（需求 4.17）。
 */
@RestController
@RequestMapping("/address/v1")
public class AddressController {

    private final AddressService addressService;
    private final AccessGuard accessGuard;

    public AddressController(AddressService addressService, AccessGuard accessGuard) {
        this.addressService = addressService;
        this.accessGuard = accessGuard;
    }

    /**
     * 我的地址。含待确认 / 已驳回 / 已停用的，每条带 `usable` 与 `unusableReason`。
     *
     * <p>v1.49 起不再返回实体：能不能用于下单由服务端算好一并下发（见技术文档 4.17），
     * 前端只管把不可用的置灰、把原因显示出来。
     *
     * <p>v3.81 起 `phone` 为**掩码**（前 3 后 2）：列表是展示场景，不该下发完整号码。
     */
    @GetMapping("/mine")
    public ApiResponse<List<AddressService.AddressView>> mine() {
        return ApiResponse.ok(addressService.listViewsByUser(UserContext.userId()));
    }

    /**
     * 单条地址（v3.81）：供「编辑地址」页回填，**返回明文手机号**。
     *
     * <p>不收 userId，只按登录用户查 —— 与 `/auth/my-phone` 同构，
     * 从入参上就不可能取到别人的号。列表与确认订单页走 `/mine` 拿掩码。
     *
     * <p>路径用 `/detail?id=` 而不是 `/{id}`：后者与既有的 `/mine` 共存时依赖
     * 「字面量优先于变量」这条匹配规则，能跑但属于隐性约定，改天有人加 `/address/summary`
     * 就会踩坑；本项目的 `/order/detail?orderId=` 也是同一写法，保持一致。
     */
    @GetMapping("/detail")
    public ApiResponse<AddressService.AddressView> detail(@RequestParam Long id) {
        return ApiResponse.ok(addressService.viewOfOwned(id, UserContext.userId()));
    }

    /** 新增 / 修改我的地址，提交后状态为待商家确认。待审核用户不能写。 */
    @PostMapping("")
    public ApiResponse<Address> save(@RequestBody AddressService.AddressCommand command) {
        accessGuard.requireApproved(UserContext.userId());
        return ApiResponse.ok(addressService.saveByUser(UserContext.userId(), command));
    }
}
