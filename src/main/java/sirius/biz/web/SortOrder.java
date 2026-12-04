/*
 * Made with all the love in the world
 * by scireum in Stuttgart, Germany
 *
 * Copyright by scireum GmbH
 * https://www.scireum.de - info@scireum.de
 */

package sirius.biz.web;

import sirius.kernel.commons.Strings;

import javax.annotation.Nullable;
import java.util.Arrays;

/**
 * Represents the supported directions for table sorting.
 */
public enum SortOrder {
    ASC("asc"), DESC("desc");

    /**
     * Contains the canonical request and storage parameter value for this sort direction.
     * <p>
     * These values are accepted by {@link #fromParameter(String)} and match the order values produced by
     * {@link TableSorting}. They are used to translate incoming table-sorting parameters into a {@link SortOrder}.
     */
    private final String parameterValue;

    SortOrder(String parameterValue) {
        this.parameterValue = parameterValue;
    }

    /**
     * Resolves the sort order for the given request or preference value.
     *
     * @param parameterValue the value to resolve, like <tt>asc</tt> or <tt>desc</tt>
     * @return the matching sort order or <tt>null</tt> if the value is empty or unknown
     */
    @Nullable
    public static SortOrder fromParameter(@Nullable String parameterValue) {
        return Arrays.stream(values())
                     .filter(order -> Strings.areEqual(order.parameterValue, parameterValue))
                     .findFirst()
                     .orElse(null);
    }

    public String getParameterValue() {
        return parameterValue;
    }
}
