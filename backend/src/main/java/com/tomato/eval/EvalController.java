package com.tomato.eval;

import com.tomato.auth.AppUser;
import com.tomato.auth.AuthService;
import com.tomato.auth.Role;
import com.tomato.auth.UserRepository;
import com.tomato.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.transaction.annotation.Transactional;
import io.swagger.v3.oas.annotations.Operation;

@RestController
@RequestMapping("/api/eval")
public class EvalController {
    private final AuthService auth;
    private final UserRepository users;
    private final JdbcTemplate jdbc;
    private final boolean enabled;

    public EvalController(AuthService auth, UserRepository users, JdbcTemplate jdbc,
                          @Value("${app.eval.enabled:false}") boolean enabled) {
        this.auth = auth; this.users = users; this.jdbc = jdbc; this.enabled = enabled;
    }

    public record Point(@NotNull Double lat, @NotNull Double lng) {}
    public record Request(@Min(0) @Max(500) int riders, @Min(0) @Max(500) int restaurants,
                          @Min(0) @Max(500) int customers, @NotNull @Valid Point near,
                          @Min(1) @Max(500) int rider_capacity) {}
    public record Rider(String id, String token, int capacity) {}
    public record Restaurant(String id, String token) {}
    public record Customer(String id, String token) {}
    public record Result(List<Rider> riders, List<Restaurant> restaurants, List<Customer> customers) {}

    @PostMapping("/actors")
    @Operation(summary="Create evaluation actors", description="Creates the requested rider, restaurant, and customer actors when EVAL_ACTORS_ENABLED is true; each count must be 0 through 500.")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Result create(@Valid @RequestBody Request request) {
        if (!enabled) throw new ApiException(404, "Not Found");
        if (request.near().lat() < -90 || request.near().lat() > 90 || request.near().lng() < -180 || request.near().lng() > 180)
            throw new ApiException(400, "near coordinates are out of range");

        var riders = new ArrayList<Rider>();
        var restaurants = new ArrayList<Restaurant>();
        var customers = new ArrayList<Customer>();
        for (int i = 0; i < request.riders(); i++) {
            AppUser user = actor("eval-rider-" + UUID.randomUUID() + "@tomato.invalid", Role.RIDER);
            jdbc.update("INSERT INTO riders (id, capacity, active_load) VALUES (?, ?, 0)", user.getId(), request.rider_capacity());
            riders.add(new Rider(user.getId().toString(), auth.tokenFor(user), request.rider_capacity()));
        }
        for (int i = 0; i < request.restaurants(); i++) {
            AppUser user = actor("eval-restaurant-" + UUID.randomUUID() + "@tomato.invalid", Role.RESTAURANT);
            jdbc.update("INSERT INTO restaurants (id, location) VALUES (?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography)",
                    user.getId(), request.near().lng(), request.near().lat());
            restaurants.add(new Restaurant(user.getId().toString(), auth.tokenFor(user)));
        }
        for (int i = 0; i < request.customers(); i++) {
            AppUser user = actor("eval-customer-" + UUID.randomUUID() + "@tomato.invalid", Role.CUSTOMER);
            customers.add(new Customer(user.getId().toString(), auth.tokenFor(user)));
        }
        return new Result(riders, restaurants, customers);
    }

    private AppUser actor(String email, Role role) {
        return users.saveAndFlush(new AppUser(email, "!eval-actor-no-login!", role));
    }
}
