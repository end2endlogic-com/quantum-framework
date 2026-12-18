package com.e2eq.framework.annotations;

import java.lang.annotation.*;

/** Only the identity authority's endpoint which resolves the request body again. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface PrincipalLookupOperation {}
