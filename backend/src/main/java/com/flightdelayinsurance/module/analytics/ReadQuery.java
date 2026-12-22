package com.flightdelayinsurance.module.analytics;

import java.util.*;
import java.util.regex.Pattern;
import java.time.LocalDate;
import static com.flightdelayinsurance.common.Inputs.bad;

/** 递归解析 SELECT。只渲染固定语法、带引号标识符、授权视图投影和绑定值。 */
final class ReadQuery {
    private static final Set<String> FUNCTIONS = Set.of("sum","count","min","max","avg","round","floor","ceil",
            "abs","nullif","ifnull","coalesce","if","year","month","day","date","dayofweek","weekday",
            "rank","dense_rank","row_number","lag","lead","first_value","last_value","stddev_pop");
    private static final Pattern TOKEN = Pattern.compile(
            "'[a-zA-Z0-9 _:-]{1,48}'|[a-zA-Z_][a-zA-Z_0-9]{0,62}|[0-9]{1,16}(?:\\.[0-9]{1,8})?|>=|<=|<>|!=|[=<>+*/().,-]");
    private static final Pattern IDENT = Pattern.compile("[a-z_][a-z_0-9]{0,62}");
    private static final Set<String> RESERVED = Set.of("select","where","join","inner","left","on","group","by",
            "order","limit","having","from","as","union","into","for","and","or","over","with","offset","window","right");

    private sealed interface Node permits Fragment,Identifier,Value,Branch {
        void render(StringBuilder out,List<Object> bindings);
    }
    private record Fragment(String sql) implements Node {
        public void render(StringBuilder out,List<Object> bindings) { out.append(sql); }
    }
    private record Identifier(String name) implements Node {
        public void render(StringBuilder out,List<Object> bindings) { out.append('`').append(name).append('`'); }
    }
    private record Value(Object value) implements Node {
        public void render(StringBuilder out,List<Object> bindings) { out.append('?'); bindings.add(value); }
    }
    private static final class Branch implements Node {
        private final List<Node> parts=new ArrayList<>();
        void add(Node n) { parts.add(n); }
        void sql(String s) { add(new Fragment(s)); }
        void id(String s) { add(new Identifier(s)); }
        public void render(StringBuilder out,List<Object> bindings) { parts.forEach(n->n.render(out,bindings)); }
    }
    private final Deque<String> tokens = new ArrayDeque<>();
    private final Set<String> ctes = new HashSet<>(), labels=new HashSet<>(), fields=new HashSet<>(), columns=new HashSet<>();
    private final Set<AnalystSql.View> views=new LinkedHashSet<>();
    private final Map<String,String> params=new LinkedHashMap<>();
    private int depth, sources, limit=100;

    ReadQuery(String source) {
        if (source.length()>4800) throw bad("语句过长");
        var matcher=TOKEN.matcher(source);
        int nesting=0;
        for (int i=0;i<source.length();) {
            if (Character.isWhitespace(source.charAt(i))) { i++; continue; }
            if (!matcher.region(i,source.length()).lookingAt() || tokens.size()>800) throw bad("查询包含不支持的符号或过长");
            String token=matcher.group();
            if (token.equals("(") && ++nesting>24) throw bad("嵌套过深");
            if (token.equals(")") && --nesting<0) throw bad("括号不匹配");
            tokens.add(token.startsWith("'")?token:token.toLowerCase(Locale.ROOT));
            i=matcher.end();
        }
        if (nesting!=0) throw bad("括号不匹配");
    }

    AnalystSql compile() {
        var root=new Branch();
        if (take("explain")) { root.sql("EXPLAIN "); params.put("operation","explain"); }
        if (take("with")) {
            root.sql("WITH ");
            do {
                String alias=id();
                if (ctes.contains(alias) || AnalystSql.VIEWS.stream().anyMatch(v->v.name().equals(alias))) throw bad("CTE 名称冲突");
                root.id(alias); need("as"); need("("); root.sql(" AS (");
                root.add(select(false)); need(")"); root.sql(") ");
                ctes.add(alias);
                if (!take(",")) break;
                root.sql(",");
            } while (true);
        }
        root.add(select(true));
        if (!tokens.isEmpty() || views.isEmpty()) throw bad("仅支持单条授权 SELECT");
        for (String col:fields)
            if (!columns.contains(col) && !labels.contains(col)) throw bad("字段未授权或不存在，请先 DESCRIBE");
        params.put("view",String.join(",",views.stream().map(AnalystSql.View::name).toList()));
        if (views.stream().anyMatch(AnalystSql.View::money)) params.put("currency","CNY");
        var bindings=new ArrayList<Object>();
        var sql=new StringBuilder();
        root.render(sql,bindings);
        return new AnalystSql(new ReportSql.Plan(sql.toString(),bindings,limit),params,List.of());
    }

    private Node select(boolean outer) {
        if (++depth>6) throw bad("子查询嵌套过深");
        need("select");
        var q=new Branch();
        q.sql(take("distinct")?"SELECT DISTINCT ":"SELECT ");
        var projected=new HashSet<String>();
        do {
            q.add(expression());
            if (take("as") || aliasAhead()) {
                String alias=id();
                if (!projected.add(alias)) throw bad("输出名称重复");
                labels.add(alias);
                q.sql(" AS "); q.id(alias);
            }
            if (!take(",")) break;
            q.sql(",");
        } while (true);
        need("from"); q.sql(" FROM "); q.add(source());
        while (is("join") || is("left") || is("inner")) {
            boolean left=take("left");
            if (!left) take("inner");
            need("join");
            q.sql(left?" LEFT JOIN ":" JOIN "); q.add(source());
            need("on"); q.sql(" ON "); q.add(expression());
        }
        if (take("where")) { q.sql(" WHERE "); q.add(expression()); }
        if (take("group")) { need("by"); q.sql(" GROUP BY "); q.add(list(false)); }
        if (take("having")) { q.sql(" HAVING "); q.add(expression()); }
        if (take("order")) { need("by"); q.sql(" ORDER BY "); q.add(list(true)); }
        if (take("limit")) {
            String raw=next();
            if (!raw.matches("[1-9][0-9]?|100")) throw bad("LIMIT 范围 1 到 100");
            int count=Integer.parseInt(raw);
            if (outer) limit=count;
            q.sql(" LIMIT "); q.add(new Value(count+(outer?1:0)));
        } else if (outer) { q.sql(" LIMIT "); q.add(new Value(limit+1)); }
        depth--;
        return q;
    }

    private Node source() {
        if (++sources>8) throw bad("关联来源太多");
        var out=new Branch();
        String original=null;
        if (take("(")) {
            out.sql("("); out.add(select(false)); need(")"); out.sql(")");
        } else {
            original=id();
            if (ctes.contains(original)) out.id(original);
            else {
                var view=AnalystSql.view(original);
                views.add(view);
                var names=new ArrayList<>(view.dims());
                names.addAll(view.metrics()); names.add(view.date());
                columns.addAll(names);
                out.sql("(SELECT "+String.join(",",names)+" FROM "+view.source()+" WHERE "+view.filter()
                        +" AND "+view.date()+">='2024-01-01' AND "+view.date()+"<'2026-01-01')");
            }
        }
        String alias=take("as") || aliasAhead()?id():original;
        if (alias==null) throw bad("派生表需要别名");
        out.sql(" AS "); out.id(alias);
        return out;
    }

    private Node list(boolean order) {
        var out=new Branch();
        do {
            out.add(expression());
            if (order && (is("asc") || is("desc"))) out.sql(" "+next());
            if (!take(",")) break;
            out.sql(",");
        } while (true);
        return out;
    }

    private Node expression() {
        var out=new Branch();
        out.add(atom());
        while (!tokens.isEmpty()) {
            if (take("is")) {
                out.sql(take("not")?" IS NOT NULL":" IS NULL"); need("null");
            } else if (take("in")) {
                need("("); out.sql(" IN ("); out.add(is("select")?select(false):list(false)); need(")"); out.sql(")");
            } else if (Set.of("+","-","*","/","=",">","<",">=","<=","!=","<>","and","or","between").contains(tokens.peek())) {
                String operator=next();
                out.sql(" "+operator+" ");
                out.add(atom());
            } else break;
        }
        return out;
    }

    private Node atom() {
        var out=new Branch();
        if (take("(")) {
            out.sql("("); out.add(is("select")?select(false):expression()); need(")"); out.sql(")");
        } else if (take("case")) {
            out.sql("CASE ");
            do {
                need("when"); out.sql("WHEN "); out.add(expression()); need("then"); out.sql(" THEN "); out.add(expression()); out.sql(" ");
            } while (is("when"));
            if (take("else")) { out.sql("ELSE "); out.add(expression()); }
            need("end"); out.sql(" END");
        } else if (take("null")) out.sql("NULL");
        else if (!tokens.isEmpty() && (tokens.peek().startsWith("'") || Character.isDigit(tokens.peek().charAt(0)))) {
            String value=next();
            if (value.startsWith("'")) {
                value=value.substring(1,value.length()-1);
                if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                    try {
                        var d=LocalDate.parse(value);
                        if (d.getYear()<2024 || d.isAfter(LocalDate.of(2026,1,1))) throw bad("超出历史范围");
                    } catch (java.time.DateTimeException e) { throw bad("日期无效"); }
                    params.merge("dateLiterals",value,(a,b)->a+","+b);
                }
                out.add(new Value(value));
            } else out.add(new Value(new java.math.BigDecimal(value)));
        } else {
            String name=id();
            if (take("(")) {
                if (!FUNCTIONS.contains(name)) throw bad("函数未授权");
                out.sql(name+"(");
                if (take("distinct")) out.sql("DISTINCT ");
                if (name.equals("count") && take("*")) out.sql("*");
                else if (!is(")")) out.add(list(false));
                need(")"); out.sql(")");
                if (take("over")) {
                    need("("); out.sql(" OVER (");
                    if (take("partition")) { need("by"); out.sql("PARTITION BY "); out.add(list(false)); }
                    if (take("order")) { need("by"); out.sql(" ORDER BY "); out.add(list(true)); }
                    need(")"); out.sql(")");
                }
            } else {
                if (take(".")) { out.id(name); out.sql("."); name=id(); }
                fields.add(name);
                out.id(name);
            }
        }
        return out;
    }

    private boolean aliasAhead() { return !tokens.isEmpty() && IDENT.matcher(tokens.peek()).matches() && !RESERVED.contains(tokens.peek()); }
    private String id() { if (!aliasAhead()) throw bad("需要字段、别名或授权视图"); return next(); }
    private boolean is(String s) { return s.equals(tokens.peek()); }
    private boolean take(String s) { if (!is(s)) return false; tokens.remove(); return true; }
    private void need(String s) { if (!take(s)) throw bad("查询需要 "+s); }
    private String next() { if (tokens.isEmpty()) throw bad("查询不完整"); return tokens.remove(); }
}
