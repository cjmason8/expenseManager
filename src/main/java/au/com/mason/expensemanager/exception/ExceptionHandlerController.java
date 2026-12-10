package au.com.mason.expensemanager.exception;

import jakarta.servlet.http.HttpServletRequest;

import org.apache.catalina.connector.ClientAbortException;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;

import au.com.mason.expensemanager.dto.ErrorDto;

@ControllerAdvice
public class ExceptionHandlerController {

	private static Logger LOGGER = LogManager.getLogger(ExceptionHandlerController.class);

	@ExceptionHandler(HttpRequestMethodNotSupportedException.class)
	public ResponseEntity<ErrorDto> methodNotSupportedHandler(HttpServletRequest request,
		HttpRequestMethodNotSupportedException e) {
		LOGGER.debug("Method not supported - {} {}", e.getMethod(), request.getServletPath());
		return new ResponseEntity<>(new ErrorDto(e.getMessage(), null), HttpStatus.METHOD_NOT_ALLOWED);
	}

	@ExceptionHandler(NoHandlerFoundException.class)
	public ResponseEntity<ErrorDto> notFoundHandler(HttpServletRequest request, NoHandlerFoundException e) {
		LOGGER.debug("No handler found - {}", request.getServletPath());
		return new ResponseEntity<>(new ErrorDto(e.getMessage(), null), HttpStatus.NOT_FOUND);
	}

	@ExceptionHandler(IllegalArgumentException.class)
	public ResponseEntity<ErrorDto> badRequestHandler(HttpServletRequest request, IllegalArgumentException e) {
		LOGGER.debug("Bad request - {} {}", request.getServletPath(), e.getMessage());
		return new ResponseEntity<>(new ErrorDto(e.getMessage(), null), HttpStatus.BAD_REQUEST);
	}

	@ExceptionHandler(MaxUploadSizeExceededException.class)
	public ResponseEntity<ErrorDto> maxUploadSizeHandler(HttpServletRequest request, MaxUploadSizeExceededException e) {
		LOGGER.warn("Upload too large - {}", request.getServletPath());
		return new ResponseEntity<>(
			new ErrorDto("Upload too large. Try fewer photos at once, or a smaller folder.", null),
			HttpStatus.PAYLOAD_TOO_LARGE);
	}

	@ExceptionHandler(ClientAbortException.class)
	public ResponseEntity<Void> clientAbortHandler(HttpServletRequest request, ClientAbortException e) {
		// Common when a long photo upload finishes after nginx/browser already timed
		// out.
		LOGGER.warn("Client aborted response - {}", request.getServletPath());
		return ResponseEntity.status(HttpStatus.REQUEST_TIMEOUT).build();
	}

	@ExceptionHandler(value = {Exception.class, RuntimeException.class})
	public ResponseEntity<ErrorDto> defaultErrorHandler(HttpServletRequest request, Exception e) {
		if (isClientAbort(e)) {
			LOGGER.warn("Client aborted response - {}", request.getServletPath());
			return ResponseEntity.status(HttpStatus.REQUEST_TIMEOUT).build();
		}

		if (e.getMessage() == null || !e.getMessage().contains("No static resource")) {
			LOGGER.error("Unhandled Exception - " + request.getServletPath(), e);
		}

		return new ResponseEntity<>(
			new ErrorDto(ExceptionUtils.getRootCauseMessage(e), ExceptionUtils.getStackTrace(e)),
			HttpStatus.INTERNAL_SERVER_ERROR);
	}

	private static boolean isClientAbort(Throwable e) {
		Throwable current = e;
		while (current != null) {
			if (current instanceof ClientAbortException
				|| current instanceof java.io.IOException && "Broken pipe".equals(current.getMessage())) {
				return true;
			}
			current = current.getCause();
		}
		return false;
	}
}
