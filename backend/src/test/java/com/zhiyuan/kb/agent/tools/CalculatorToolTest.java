package com.zhiyuan.kb.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CalculatorTool 单元测试：四则运算、优先级/括号/一元负号、小数与负数、非法表达式与除零。
 */
class CalculatorToolTest {

    private final CalculatorTool tool = new CalculatorTool();

    @Test
    void execute_evaluatesArithmeticExpressions() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("1+2*3", "7");
        cases.put("(3 + 5) * 2 / 4", "4");
        cases.put("2 + 3 * 4 - 6 / 2", "11");
        cases.put("10 / 4", "2.5");
        cases.put("-3 + 5", "2");
        cases.put("2 * -3", "-6");
        cases.put(".5 + .5", "1");
        cases.put("1.5 * 2", "3");
        cases.put(" 1 + 2 * ( 3 - 1 ) ", "5");
        cases.put("((((1))))", "1");
        cases.put("1--2", "3");
        cases.put("100 - 30 - 20", "50");
        cases.put("8 / 2 / 2", "2");
        cases.put("0 - 0", "0");
        cases.put("-0.0 + 0", "0");
        cases.put("2.5 * 4", "10");
        cases.put("1.25 + 2.75", "4");
        cases.put("-(2 + 3) * 2", "-10");

        for (Map.Entry<String, String> entry : cases.entrySet()) {
            assertThat(tool.execute(Map.of("expression", entry.getKey())))
                    .as("表达式 %s", entry.getKey())
                    .isEqualTo(entry.getValue());
        }
    }

    @Test
    void execute_numericArgValue_isConvertedToString() {
        assertThat(tool.execute(Map.of("expression", 42))).isEqualTo("42");
    }

    @Test
    void execute_missingOrBlankExpression_throws() {
        assertThatThrownBy(() -> tool.execute(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("calculator 缺少必填参数 expression");
        assertThatThrownBy(() -> tool.execute(Map.of("expression", "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("calculator 缺少必填参数 expression");
        assertThatThrownBy(() -> tool.execute(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("calculator 缺少必填参数 expression");
    }

    @Test
    void execute_divisionByZero_throws() {
        assertThatThrownBy(() -> tool.execute(Map.of("expression", "1/0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("除数不能为 0");
        assertThatThrownBy(() -> tool.execute(Map.of("expression", "1/(2-2)")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("除数不能为 0");
        assertThatThrownBy(() -> tool.execute(Map.of("expression", "0/0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("除数不能为 0");
    }

    @Test
    void execute_malformedExpressions_throw() {
        assertThatThrownBy(() -> tool.execute(Map.of("expression", "(1+2")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("计算表达式括号不匹配");
        assertThatThrownBy(() -> tool.execute(Map.of("expression", "1+")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少操作数");
        assertThatThrownBy(() -> tool.execute(Map.of("expression", "12.")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法数字");
        assertThatThrownBy(() -> tool.execute(Map.of("expression", ".")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法数字");

        String[] invalid = {"abc", "1+2)", "2^3", "1e3", "1//2", "()", "1 2", "1.2.3", "System.exit(0)", "1+*2"};
        for (String expression : invalid) {
            assertThatThrownBy(() -> tool.execute(Map.of("expression", expression)))
                    .as("非法表达式 %s", expression)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void execute_overlongExpression_throws() {
        String expression = "1" + "+1".repeat(100);

        assertThatThrownBy(() -> tool.execute(Map.of("expression", expression)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("过长");
    }

    @Test
    void nameDescriptionAndSchema_followToolContract() {
        assertThat(tool.name()).isEqualTo("calculator");
        assertThat(tool.description()).contains("四则运算");

        Map<String, Object> schema = tool.parametersSchema();
        assertThat(schema.get("type")).isEqualTo("object");
        assertThat(schema.get("required")).isEqualTo(java.util.List.of("expression"));
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        assertThat(properties).containsKey("expression");
    }
}
