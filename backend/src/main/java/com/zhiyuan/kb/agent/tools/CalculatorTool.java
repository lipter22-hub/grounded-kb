package com.zhiyuan.kb.agent.tools;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 计算器工具：安全求值四则运算表达式（仅允许数字、小数点、+ - * /、括号与空白）。
 *
 * <p>不依赖任何脚本引擎（避免注入风险），使用手写递归下降解析器：</p>
 * <pre>
 * expression := term (('+' | '-') term)*
 * term       := factor (('*' | '/') factor)*
 * factor     := ('+' | '-') factor | number | '(' expression ')'
 * </pre>
 *
 * <p>非法字符、括号不匹配、缺操作数、除以 0、结果非有限值等都会抛
 * {@link IllegalArgumentException}，由 AgentService 转成错误文本回传给模型。</p>
 */
@Component
public class CalculatorTool implements AgentTool {

    /** 表达式最大长度：防止异常超长输入拖慢解析。 */
    static final int MAX_EXPRESSION_LENGTH = 200;

    @Override
    public String name() {
        return "calculator";
    }

    @Override
    public String description() {
        return "计算四则运算数学表达式（支持数字、小数、+ - * / 与括号），返回计算结果。";
    }

    @Override
    public Map<String, Object> parametersSchema() {
        Map<String, Object> expression = new LinkedHashMap<>();
        expression.put("type", "string");
        expression.put("description", "要计算的数学表达式，例如 (3 + 5) * 2 / 4");
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of("expression", expression));
        schema.put("required", List.of("expression"));
        return schema;
    }

    @Override
    public String execute(Map<String, Object> args) {
        Object raw = args == null ? null : args.get("expression");
        if (raw == null || String.valueOf(raw).isBlank()) {
            throw new IllegalArgumentException("calculator 缺少必填参数 expression");
        }
        double value = evaluate(String.valueOf(raw));
        return format(value);
    }

    /**
     * 解析并计算表达式。
     *
     * @param expression 表达式文本
     * @return 计算结果
     * @throws IllegalArgumentException 表达式非法或计算失败
     */
    static double evaluate(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("计算表达式不能为空");
        }
        if (expression.length() > MAX_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException("计算表达式过长（最多 " + MAX_EXPRESSION_LENGTH + " 个字符）");
        }
        Parser parser = new Parser(expression);
        double value = parser.parseExpression();
        parser.skipWhitespace();
        if (!parser.isAtEnd()) {
            throw new IllegalArgumentException("计算表达式包含非法字符: '" + parser.current() + "'");
        }
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("计算结果无效：可能除以了 0");
        }
        return value;
    }

    /** 结果格式化：整数不带小数点；小数用十进制字符串（避免科学计数法）；-0 归一成 0。 */
    static String format(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("计算结果无效：可能除以了 0");
        }
        if (Math.abs(value) < 1e-12) {
            value = 0.0d;
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return String.valueOf((long) value);
        }
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    /** 递归下降解析器：只接受数字/小数点/运算符/括号/空白，其它字符直接报错。 */
    private static final class Parser {

        private final String text;
        private int pos;

        private Parser(String text) {
            this.text = text;
        }

        private boolean isAtEnd() {
            return pos >= text.length();
        }

        private char current() {
            return text.charAt(pos);
        }

        private void skipWhitespace() {
            while (!isAtEnd() && Character.isWhitespace(current())) {
                pos++;
            }
        }

        /** expression := term (('+' | '-') term)* */
        private double parseExpression() {
            double value = parseTerm();
            while (true) {
                skipWhitespace();
                if (isAtEnd()) {
                    return value;
                }
                char op = current();
                if (op != '+' && op != '-') {
                    return value;
                }
                pos++;
                double right = parseTerm();
                value = op == '+' ? value + right : value - right;
                if (Double.isNaN(value) || Double.isInfinite(value)) {
                    throw new IllegalArgumentException("计算结果无效：可能除以了 0");
                }
            }
        }

        /** term := factor (('*' | '/') factor)* */
        private double parseTerm() {
            double value = parseFactor();
            while (true) {
                skipWhitespace();
                if (isAtEnd()) {
                    return value;
                }
                char op = current();
                if (op != '*' && op != '/') {
                    return value;
                }
                pos++;
                double right = parseFactor();
                if (op == '*') {
                    value = value * right;
                } else {
                    if (right == 0.0d) {
                        throw new IllegalArgumentException("计算表达式非法：除数不能为 0");
                    }
                    value = value / right;
                }
                if (Double.isNaN(value) || Double.isInfinite(value)) {
                    throw new IllegalArgumentException("计算结果无效：可能除以了 0");
                }
            }
        }

        /** factor := ('+' | '-') factor | number | '(' expression ')' */
        private double parseFactor() {
            skipWhitespace();
            if (isAtEnd()) {
                throw new IllegalArgumentException("计算表达式不完整：缺少操作数");
            }
            char c = current();
            if (c == '+') {
                pos++;
                return parseFactor();
            }
            if (c == '-') {
                pos++;
                return -parseFactor();
            }
            if (c == '(') {
                pos++;
                double value = parseExpression();
                skipWhitespace();
                if (isAtEnd() || current() != ')') {
                    throw new IllegalArgumentException("计算表达式括号不匹配");
                }
                pos++;
                return value;
            }
            if (Character.isDigit(c) || c == '.') {
                return parseNumber();
            }
            throw new IllegalArgumentException("计算表达式包含非法字符: '" + c + "'");
        }

        /** number := digits ['.' digits]；支持 "12"、".5"、"12.5" 等，拒绝 "1.2.3"、"1e3"。 */
        private double parseNumber() {
            int start = pos;
            boolean hasDigit = false;
            boolean hasDot = false;
            while (!isAtEnd()) {
                char c = current();
                if (Character.isDigit(c)) {
                    hasDigit = true;
                    pos++;
                } else if (c == '.' && !hasDot) {
                    hasDot = true;
                    pos++;
                } else {
                    break;
                }
            }
            if (!hasDigit || pos == start || text.charAt(pos - 1) == '.') {
                throw new IllegalArgumentException("计算表达式包含非法数字");
            }
            try {
                return Double.parseDouble(text.substring(start, pos));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("计算表达式包含非法数字");
            }
        }
    }
}
