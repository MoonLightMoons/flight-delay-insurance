package com.flightdelayinsurance.common.exception;

import com.flightdelayinsurance.common.api.ApiResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusinessException(BusinessException exception) {
        return ResponseEntity.status(exception.getStatus())
                .body(ApiResponse.failure(exception.getStatus().value(), exception.getMessage()));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception exception, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        ApiResponse<Void> response = ApiResponse.failure(status.value(), errorMessage(exception, status));
        return super.handleExceptionInternal(exception, response, headers, status, request);
    }

    private String errorMessage(Exception exception, HttpStatusCode status) {
        if (exception instanceof MethodArgumentNotValidException validationException) {
            return validationException.getBindingResult().getFieldErrors().stream()
                    .findFirst()
                    .map(error -> error.getField() + " " + error.getDefaultMessage())
                    .orElse("请求参数校验失败");
        }

        if (exception instanceof HttpMessageNotReadableException) {
            return "请求体格式错误";
        }

        HttpStatus httpStatus = HttpStatus.resolve(status.value());
        return httpStatus == null ? "请求失败" : httpStatus.getReasonPhrase();
    }

    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> conflict(Exception error) {
        return failure(409,"数据重复或关联记录不符合约束",error);
    }

    @ExceptionHandler({org.springframework.dao.DataAccessException.class,
            org.springframework.transaction.TransactionException.class})
    public ResponseEntity<ApiResponse<Void>> database(Exception error) {
        return failure(503,"数据库服务暂不可用，请稍后以原请求号查询",error);
    }

    @ExceptionHandler(org.springframework.beans.BeanInstantiationException.class)
    public ResponseEntity<ApiResponse<Void>> bind(org.springframework.beans.BeanInstantiationException error) {
        if (error.getMostSpecificCause() instanceof BusinessException ex) return handleBusinessException(ex);
        return unexpected(error);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> unexpected(Exception error) {
        return failure(500,"系统处理异常",error);
    }

    private ResponseEntity<ApiResponse<Void>> failure(int status,String message,Exception error) {
        logger.warn("请求异常 "+status+" "+error.getClass().getSimpleName());
        return ResponseEntity.status(status).body(ApiResponse.failure(status,message));
    }
}
