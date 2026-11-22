package org.tiatesting.core.persistence;

/**
 * Builds trigger names longer than the 1024 characters {@code trigger_name} was once limited to,
 * for the tests that check the trigger tables store them in full.
 */
final class LongTriggerNames {

    private LongTriggerNames() {
    }

    /**
     * Build the descriptor of a constructor with 40 object parameters, in the
     * {@code <owner>.<init>.(...)V} form a {@code SOURCE_METHOD} trigger carries. Each parameter
     * adds about 45 characters, so the result is well over 1024 characters long.
     *
     * @return the constructor descriptor
     */
    static String highArityConstructorDescriptor() {
        StringBuilder name = new StringBuilder("com/example/widgets/WidgetAssembler.<init>.(");
        for (int i = 0; i < 40; i++) {
            name.append("Lcom/example/widgets/parts/WidgetPartNumber").append(i).append(';');
        }
        return name.append(")V").toString();
    }
}
