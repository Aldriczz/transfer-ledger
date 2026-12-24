package dev.aldric.common;

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** Both services accept the same token. The ledger signs it, and each service checks the signature itself. */
@Configuration
@SecurityScheme(name = "token", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
public class SecurityConfig {

	public static final String ISSUER = "transfer-ledger";

	/** @param publicKeys the ledger has them itself, and every other service reads them from the ledger */
	@Bean
	JwtDecoder jwtDecoder(JWKSource<SecurityContext> publicKeys, EndedTokens ended) {
		// Only this algorithm, whatever the token says about itself. Otherwise somebody could sign a token
		// with HMAC and use the public key, which everybody has, as the secret.
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(publicKeys)
				.jwsAlgorithms(allowed -> {
					allowed.clear();
					allowed.add(SignatureAlgorithm.RS256);
				}).build();
		// Checks the expiry time as well as the issuer.
		decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(ISSUER), ended));
		return decoder;
	}

	@Bean
	SecurityFilterChain security(HttpSecurity http,
			@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) throws Exception {
		AuthenticationEntryPoint refuse = (request, response, e) -> {
			response.setHeader("WWW-Authenticate", "Bearer");
			errors.resolveException(request, response, null, e);
		};
		return http
				.authorizeHttpRequests(rules -> rules
						.requestMatchers(HttpMethod.POST, "/auth/token").permitAll()
						.requestMatchers(HttpMethod.GET, "/.well-known/jwks.json").permitAll()
						// Metrics need no login: our tokens end after 30 minutes, and a collector would need a password to
						// get new ones. They are counts and times without names or accounts, but still nothing for the
						// public, so a proxy on the internet must not pass on /actuator.
						.requestMatchers("/actuator/health/**", "/actuator/prometheus").permitAll()
						.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
						// Only the empty page. Its data comes from /operations and needs an operator.
						.requestMatchers(HttpMethod.GET, "/dashboard/**").permitAll()
						.requestMatchers("/reconciliation", "/operations/**").hasAuthority("SCOPE_operator")
						.anyRequest().authenticated())
				// CSRF attacks rely on cookies. This API only reads the Authorization header.
				.csrf(csrf -> csrf.disable())
				.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.oauth2ResourceServer(server -> server
						.jwt(jwt -> {
						})
						.authenticationEntryPoint(refuse)
						// Without this, a token that cannot be checked at the moment would end as an error page.
						.withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
							@Override
							public <F extends BearerTokenAuthenticationFilter> F postProcess(F filter) {
								filter.setAuthenticationFailureHandler(refuse::commence);
								return filter;
							}
						})
						.accessDeniedHandler((request, response, e) -> errors.resolveException(request, response, null, e)))
				.build();
	}
}
