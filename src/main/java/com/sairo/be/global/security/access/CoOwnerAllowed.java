package com.sairo.be.global.security.access;

import com.sairo.be.global.port.CoOwnerAuthority;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface CoOwnerAllowed {

  CoOwnerAuthority.Permission value();
}
