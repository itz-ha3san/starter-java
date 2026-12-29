package edu.softwarelab.starter.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import edu.softwarelab.starter.integration.s1.S1AuthClient;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Same-origin proxy for S1 {@code POST /api/v1/auth/login} so the console can
 * sign in with S1 credentials without exposing cross-origin calls or storing
 * credentials/tokens in persistent storage.
 */
@RestController
@RequestMapping("/api/v1/auth")
public class S1AuthController {

    private final S1AuthClient s1AuthClient;

    public S1AuthController(S1AuthClient s1AuthClient) {
        this.s1AuthClient = s1AuthClient;
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponseDto> login(@Valid @RequestBody LoginRequestDto request) {
        String accessToken = s1AuthClient.login(request.nationalCode(), request.password());
        return ResponseEntity.ok(new LoginResponseDto(accessToken));
    }

    public record LoginRequestDto(
            @JsonProperty("national_code")
            @NotBlank(message = "national_code is required")
            @Size(max = 32, message = "national_code must be at most 32 characters")
            String nationalCode,

            @JsonProperty("password")
            @NotBlank(message = "password is required")
            @Size(max = 256, message = "password must be at most 256 characters")
            String password) {}

    public record LoginResponseDto(@JsonProperty("access_token") String accessToken) {}
}
