/*
 * Made with all the love in the world
 * by scireum in Stuttgart, Germany
 *
 * Copyright by scireum GmbH
 * https://www.scireum.de - info@scireum.de
 */

package sirius.biz.tycho.smart;

/**
 * Describes a "smart value" which is kind of an annotation or extra information for an entity.
 * <p>
 * Smart values are provided by {@link SmartValueProvider SmartValueProviders} and can provide a link or action along
 * with a text to copy to the clipboard.
 * <p>
 * This can be e.g. used to reveal the phone number or email address for a user listed in a card or table.
 */
public record SmartValue(String icon, String label, String action, String copyPayload, boolean postRequest) {

    /**
     * Creates a smart value whose action is invoked via a GET request.
     *
     * @param icon        the icon to show
     * @param label       the label to show
     * @param action      the link to open when the value is clicked, e.g. a <tt>mailto:</tt> URL
     * @param copyPayload the text to copy to the clipboard, or <tt>null</tt> if there is nothing to copy
     */
    public SmartValue(String icon, String label, String action, String copyPayload) {
        this(icon, label, action, copyPayload, false);
    }
}
