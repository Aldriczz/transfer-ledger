package dev.aldric.ledger.limits;

import java.security.Principal;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Counts every request that may change something, for each customer. Reading is not limited. */
@Component
class ChangeLimit implements HandlerInterceptor, WebMvcConfigurer {

	private final Limits limits;

	ChangeLimit(Limits limits) {
		this.limits = limits;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(this);
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		// Nobody during a login. That has limits of its own.
		Principal customer = request.getUserPrincipal();
		if (customer != null && !request.getMethod().equals("GET")) {
			limits.countChange(customer.getName());
		}
		return true;
	}
}
