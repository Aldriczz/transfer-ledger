package dev.aldric.bank;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Everything except the health checks needs the key that the bank gave to the ledger. */
@Component
class ApiKeyFilter extends OncePerRequestFilter {

	private final byte[] apiKey;

	ApiKeyFilter(@Value("${bank.api-key}") String apiKey) {
		if (apiKey.isBlank()) {
			throw new IllegalStateException("bank.api-key must not be empty");
		}
		this.apiKey = apiKey.getBytes(StandardCharsets.UTF_8);
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return request.getRequestURI().startsWith("/actuator/health");
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain next)
			throws ServletException, IOException {
		String given = request.getHeader("X-Api-Key");
		// isEqual takes the same time for every wrong key, so the time does not help to guess it.
		if (given == null || !MessageDigest.isEqual(apiKey, given.getBytes(StandardCharsets.UTF_8))) {
			response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
			return;
		}
		next.doFilter(request, response);
	}
}
