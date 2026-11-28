package org.openstatic;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParserFactory;

import org.jdom2.Document;
import org.jdom2.Element;
import org.jdom2.JDOMException;
import org.jdom2.Namespace;
import org.jdom2.filter.Filters;
import org.jdom2.input.SAXBuilder;
import org.jdom2.input.sax.XMLReaderJDOMFactory;
import org.xml.sax.XMLReader;

/**
 * A small AWT-free SVG rasterizer for icons. Supports paths, basic shapes, transforms, nested svg,
 * use/symbol, simple CSS selectors, solid colors, linear/radial gradients, strokes, opacity, and clip paths.
 * Text, images, filters, masks, patterns, markers, and dashes are ignored.
 */
final class SvgRenderer
{
    private static final int SUBSAMPLES = 4;
    private static final int MAX_ELEMENTS = 20_000;
    private static final int MAX_POINTS = 400_000;
    private static final int MAX_USE_DEPTH = 8;
    private static final String SVG_NS = "http://www.w3.org/2000/svg";
    private static final Namespace XLINK = Namespace.getNamespace("xlink", "http://www.w3.org/1999/xlink");
    private static final Set<String> NOT_RENDERED = Set.of("defs", "clipPath", "mask", "pattern", "symbol",
        "linearGradient", "radialGradient", "style", "script", "title", "desc", "metadata", "filter", "marker",
        "text", "image", "foreignObject");
    private static final List<String> PROPERTIES = List.of("fill", "stroke", "stroke-width", "fill-opacity",
        "stroke-opacity", "opacity", "fill-rule", "clip-rule", "color", "stroke-linecap", "stroke-linejoin",
        "stroke-miterlimit", "display", "visibility", "clip-path", "stop-color", "stop-opacity");
    private static final Pattern NUMBER = Pattern.compile("^\\s*([+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)\\s*([a-zA-Z%]*)\\s*$");
    private static final Pattern TRANSFORM = Pattern.compile("(matrix|translate|scale|rotate|skewX|skewY)\\s*\\(([^)]*)\\)");
    private static final Pattern SELECTOR = Pattern.compile("^([a-zA-Z][\\w-]*|\\*)?((?:[.#][\\w-]+)*)$");

    private final Map<String, Element> ids = new HashMap<>();
    private final List<CssRule> rules = new ArrayList<>();
    private int width;
    private int height;
    private double viewportWidth;
    private double viewportHeight;
    private float[] red;
    private float[] green;
    private float[] blue;
    private float[] alpha;
    private int points;
    private int visited;

    private SvgRenderer() {}

    static boolean looksLikeSvg(byte[] bytes)
    {
        String head = new String(bytes, 0, Math.min(bytes.length, 4096), StandardCharsets.ISO_8859_1);
        if (head.startsWith("\u00ef\u00bb\u00bf"))
            head = head.substring(3);
        head = head.stripLeading().toLowerCase(Locale.ROOT);
        return head.startsWith("<") && head.contains("<svg") && !head.contains("<html");
    }

    static IconRaster render(byte[] bytes, int size) throws IOException
    {
        // Only ASCII-compatible encodings are accepted so the entity check below cannot be bypassed.
        if (bytes.length >= 2 && (bytes[0] == 0 || bytes[1] == 0 || (bytes[0] & 0xff) == 0xfe || (bytes[0] & 0xff) == 0xff))
            throw new IOException("Unsupported SVG encoding");
        if (new String(bytes, StandardCharsets.ISO_8859_1).contains("<!ENTITY"))
            throw new IOException("SVG entity declarations are not supported");
        Document document;
        try
        {
            // A private parser factory: JDOM's default factory is shared, and the feed parser disallows DOCTYPEs on it.
            SAXBuilder builder = new SAXBuilder(new XMLReaderJDOMFactory()
            {
                @Override
                public XMLReader createXMLReader() throws JDOMException
                {
                    try
                    {
                        SAXParserFactory factory = SAXParserFactory.newInstance();
                        factory.setNamespaceAware(true);
                        factory.setValidating(false);
                        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                        XMLReader reader = factory.newSAXParser().getXMLReader();
                        // Icons commonly carry an SVG 1.1 DOCTYPE; entity declarations are rejected above and DTDs are never loaded.
                        reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
                        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                        reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
                        return reader;
                    }
                    catch (Exception e)
                    {
                        throw new JDOMException("Cannot create an XML parser", e);
                    }
                }

                @Override
                public boolean isValidating()
                {
                    return false;
                }
            });
            builder.setExpandEntities(false);
            document = builder.build(new ByteArrayInputStream(bytes));
        }
        catch (JDOMException e)
        {
            throw new IOException("Invalid SVG: " + e.getMessage(), e);
        }
        Element root = document.getRootElement();
        if (!root.getName().equals("svg") || !isSvg(root))
            throw new IOException("Document is not an SVG image");
        SvgRenderer renderer = new SvgRenderer();
        return renderer.draw(root, size);
    }

    private IconRaster draw(Element root, int size) throws IOException
    {
        int elements = 0;
        for (Element element : root.getDescendants(Filters.element()))
        {
            if (++elements > MAX_ELEMENTS)
                throw new IOException("SVG has too many elements");
            String id = element.getAttributeValue("id");
            if (id != null)
                ids.putIfAbsent(id.trim(), element);
            if (element.getName().equals("style") && isSvg(element))
                parseStylesheet(element.getText());
        }
        rules.sort(Comparator.comparingInt(CssRule::ids).thenComparingInt(CssRule::classes)
            .thenComparingInt(CssRule::tags).thenComparingInt(CssRule::order));

        double[] viewBox = numbers(root.getAttributeValue("viewBox"));
        if (viewBox.length != 4 || viewBox[2] <= 0 || viewBox[3] <= 0)
            viewBox = null;
        Double rootWidth = absoluteLength(root.getAttributeValue("width"));
        Double rootHeight = absoluteLength(root.getAttributeValue("height"));
        double aspectWidth;
        double aspectHeight;
        if (rootWidth != null && rootHeight != null && rootWidth > 0 && rootHeight > 0)
        {
            aspectWidth = rootWidth;
            aspectHeight = rootHeight;
        }
        else if (viewBox != null)
        {
            aspectWidth = viewBox[2];
            aspectHeight = viewBox[3];
        }
        else
        {
            double side = rootWidth != null && rootWidth > 0 ? rootWidth : rootHeight != null && rootHeight > 0 ? rootHeight : 100;
            aspectWidth = side;
            aspectHeight = side;
        }
        if (viewBox == null)
            viewBox = new double[] { 0, 0, aspectWidth, aspectHeight };
        if (aspectWidth >= aspectHeight)
        {
            width = size;
            height = Math.max(1, (int) Math.round(size * aspectHeight / aspectWidth));
        }
        else
        {
            height = size;
            width = Math.max(1, (int) Math.round(size * aspectWidth / aspectHeight));
        }
        viewportWidth = viewBox[2];
        viewportHeight = viewBox[3];
        red = new float[width * height];
        green = new float[width * height];
        blue = new float[width * height];
        alpha = new float[width * height];

        Map<String, String> declarations = declarations(root);
        if ("none".equals(declarations.get("display")))
            throw new IOException("SVG is not displayed");
        Style style = apply(new Style(), declarations);
        Matrix matrix = viewBoxTransform(viewBox, width, height, root.getAttributeValue("preserveAspectRatio"));
        float[] clip = clip(declarations, matrix, null, null);
        renderChildren(root, matrix, style, clip, 0);

        int[] pixels = new int[width * height];
        for (int i = 0; i < pixels.length; i++)
        {
            float a = Math.min(1, alpha[i]);
            if (a <= 0)
                continue;
            int r = Math.round(Math.min(1, red[i] / a) * 255);
            int g = Math.round(Math.min(1, green[i] / a) * 255);
            int b = Math.round(Math.min(1, blue[i] / a) * 255);
            pixels[i] = Math.round(a * 255) << 24 | r << 16 | g << 8 | b;
        }
        return new IconRaster(width, height, pixels);
    }

    private static boolean isSvg(Element element)
    {
        String uri = element.getNamespaceURI();
        return uri == null || uri.isEmpty() || uri.equals(SVG_NS);
    }

    private static String href(Element element)
    {
        String value = element.getAttributeValue("href");
        if (value == null)
            value = element.getAttributeValue("href", XLINK);
        return value == null ? null : value.trim();
    }

    private Element reference(String value)
    {
        if (value == null)
            return null;
        String id = value.trim();
        if (id.startsWith("url("))
        {
            int end = id.indexOf(')');
            id = end < 0 ? "" : id.substring(4, end).trim().replace("\"", "").replace("'", "");
        }
        return id.startsWith("#") ? ids.get(id.substring(1)) : null;
    }

    private void renderChildren(Element parent, Matrix matrix, Style style, float[] clip, int depth) throws IOException
    {
        for (Element child : parent.getChildren())
            render(child, matrix, style, clip, depth);
    }

    private void render(Element element, Matrix parentMatrix, Style parentStyle, float[] parentClip, int depth) throws IOException
    {
        if (!isSvg(element))
            return;
        if (++visited > MAX_ELEMENTS * 4)
            throw new IOException("SVG is too complex");
        String name = element.getName();
        if (NOT_RENDERED.contains(name))
            return;
        Map<String, String> declarations = declarations(element);
        if ("none".equals(declarations.get("display")))
            return;
        Style style = apply(parentStyle, declarations);
        Matrix matrix = parentMatrix.times(transform(element.getAttributeValue("transform")));
        switch (name)
        {
            case "g", "a", "switch" -> renderChildren(element, matrix, style, clip(declarations, matrix, null, parentClip), depth);
            case "svg" -> {
                double x = length(element.getAttributeValue("x"), viewportWidth, 0);
                double y = length(element.getAttributeValue("y"), viewportHeight, 0);
                double w = length(element.getAttributeValue("width"), viewportWidth, viewportWidth);
                double h = length(element.getAttributeValue("height"), viewportHeight, viewportHeight);
                Matrix nested = matrix.times(Matrix.translate(x, y));
                double[] viewBox = numbers(element.getAttributeValue("viewBox"));
                if (viewBox.length == 4 && viewBox[2] > 0 && viewBox[3] > 0 && w > 0 && h > 0)
                    nested = nested.times(viewBoxTransform(viewBox, w, h, element.getAttributeValue("preserveAspectRatio")));
                renderChildren(element, nested, style, clip(declarations, matrix, null, parentClip), depth);
            }
            case "use" -> {
                Element target = reference(href(element));
                if (target == null || depth >= MAX_USE_DEPTH || !isSvg(target))
                    return;
                Matrix used = matrix.times(Matrix.translate(length(element.getAttributeValue("x"), viewportWidth, 0),
                    length(element.getAttributeValue("y"), viewportHeight, 0)));
                float[] clip = clip(declarations, matrix, null, parentClip);
                if (target.getName().equals("symbol"))
                {
                    Map<String, String> symbolDeclarations = declarations(target);
                    Style symbolStyle = apply(style, symbolDeclarations);
                    double[] viewBox = numbers(target.getAttributeValue("viewBox"));
                    double w = length(element.getAttributeValue("width"), viewportWidth, viewBox.length == 4 ? viewBox[2] : viewportWidth);
                    double h = length(element.getAttributeValue("height"), viewportHeight, viewBox.length == 4 ? viewBox[3] : viewportHeight);
                    if (viewBox.length == 4 && viewBox[2] > 0 && viewBox[3] > 0 && w > 0 && h > 0)
                        used = used.times(viewBoxTransform(viewBox, w, h, target.getAttributeValue("preserveAspectRatio")));
                    renderChildren(target, used, symbolStyle, clip, depth + 1);
                }
                else
                    render(target, used, style, clip, depth + 1);
            }
            default -> {
                Shape shape = shape(element, matrix);
                if (shape == null || !style.visible)
                    return;
                float[] clip = clip(declarations, matrix, shape.bounds(), parentClip);
                Paint fill = paint(style.fill, style, style.fillOpacity * style.opacity, matrix, shape.bounds());
                if (fill != null)
                    composite(rasterize(shape.paths(), style.fillEvenOdd), fill, clip);
                double strokeWidth = style.strokeWidth * Math.sqrt(Math.abs(matrix.det()));
                Paint stroke = strokeWidth > 0 ? paint(style.stroke, style, style.strokeOpacity * style.opacity, matrix, shape.bounds()) : null;
                if (stroke != null)
                    composite(rasterize(stroke(shape, strokeWidth, style), false), stroke, clip);
            }
        }
    }

    private static final class Style
    {
        String fill = "black";
        String stroke = "none";
        String color = "black";
        double strokeWidth = 1;
        double fillOpacity = 1;
        double strokeOpacity = 1;
        double opacity = 1;
        boolean fillEvenOdd;
        boolean clipEvenOdd;
        String lineCap = "butt";
        String lineJoin = "miter";
        double miterLimit = 4;
        boolean visible = true;

        Style copy()
        {
            Style copy = new Style();
            copy.fill = fill;
            copy.stroke = stroke;
            copy.color = color;
            copy.strokeWidth = strokeWidth;
            copy.fillOpacity = fillOpacity;
            copy.strokeOpacity = strokeOpacity;
            copy.opacity = opacity;
            copy.fillEvenOdd = fillEvenOdd;
            copy.clipEvenOdd = clipEvenOdd;
            copy.lineCap = lineCap;
            copy.lineJoin = lineJoin;
            copy.miterLimit = miterLimit;
            copy.visible = visible;
            return copy;
        }
    }

    private record CssRule(int ids, int classes, int tags, int order, String tag, List<String> classNames,
        List<String> idNames, Map<String, String> declarations)
    {
        boolean matches(Element element)
        {
            if (tag != null && !tag.equals(element.getName()))
                return false;
            String id = element.getAttributeValue("id");
            for (String required : idNames)
                if (id == null || !id.trim().equals(required))
                    return false;
            List<String> classes = List.of(element.getAttributeValue("class", "").trim().split("\\s+"));
            return classes.containsAll(classNames);
        }
    }

    private void parseStylesheet(String css)
    {
        String text = css.replaceAll("(?s)/\\*.*?\\*/", "");
        int i = 0;
        while (i < text.length())
        {
            int open = text.indexOf('{', i);
            if (open < 0)
                return;
            String selectors = text.substring(i, open).trim();
            int close;
            if (selectors.startsWith("@"))
            {
                // Skip at-rules, including nested blocks such as @media.
                int nesting = 0;
                close = open;
                for (; close < text.length(); close++)
                {
                    if (text.charAt(close) == '{')
                        nesting++;
                    else if (text.charAt(close) == '}' && --nesting == 0)
                        break;
                }
                i = close + 1;
                continue;
            }
            close = text.indexOf('}', open);
            if (close < 0)
                return;
            Map<String, String> declarations = parseDeclarations(text.substring(open + 1, close));
            for (String selector : selectors.split(","))
            {
                Matcher matcher = SELECTOR.matcher(selector.trim());
                if (selector.isBlank() || !matcher.matches())
                    continue;
                String tag = matcher.group(1) == null || matcher.group(1).equals("*") ? null : matcher.group(1);
                List<String> classNames = new ArrayList<>();
                List<String> idNames = new ArrayList<>();
                Matcher parts = Pattern.compile("([.#])([\\w-]+)").matcher(matcher.group(2));
                while (parts.find())
                    (parts.group(1).equals(".") ? classNames : idNames).add(parts.group(2));
                rules.add(new CssRule(idNames.size(), classNames.size(), tag == null ? 0 : 1, rules.size(), tag,
                    classNames, idNames, declarations));
            }
            i = close + 1;
        }
    }

    private static Map<String, String> parseDeclarations(String text)
    {
        Map<String, String> declarations = new LinkedHashMap<>();
        for (String declaration : text.split(";"))
        {
            int colon = declaration.indexOf(':');
            if (colon <= 0)
                continue;
            String value = declaration.substring(colon + 1).replaceAll("(?i)!\\s*important", "").trim();
            declarations.put(declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT), value);
        }
        return declarations;
    }

    /** Presentation attributes, then stylesheet rules by specificity, then the style attribute. */
    private Map<String, String> declarations(Element element)
    {
        Map<String, String> values = new HashMap<>();
        for (String property : PROPERTIES)
        {
            String value = element.getAttributeValue(property);
            if (value != null)
                values.put(property, value.trim());
        }
        for (CssRule rule : rules)
            if (rule.matches(element))
                values.putAll(rule.declarations());
        String style = element.getAttributeValue("style");
        if (style != null)
            values.putAll(parseDeclarations(style));
        return values;
    }

    private Style apply(Style parent, Map<String, String> declarations)
    {
        Style style = parent.copy();
        for (Map.Entry<String, String> entry : declarations.entrySet())
        {
            String value = entry.getValue();
            if (value.equalsIgnoreCase("inherit"))
                continue;
            String lower = value.toLowerCase(Locale.ROOT);
            switch (entry.getKey())
            {
                case "fill" -> style.fill = value;
                case "stroke" -> style.stroke = value;
                case "color" -> style.color = value;
                case "stroke-width" -> {
                    double width = length(value, Math.sqrt((viewportWidth * viewportWidth + viewportHeight * viewportHeight) / 2), -1);
                    if (width >= 0)
                        style.strokeWidth = width;
                }
                case "fill-opacity" -> style.fillOpacity = fraction(value, style.fillOpacity);
                case "stroke-opacity" -> style.strokeOpacity = fraction(value, style.strokeOpacity);
                // Group opacity is approximated by applying it to each descendant.
                case "opacity" -> style.opacity = parent.opacity * fraction(value, 1);
                case "fill-rule" -> style.fillEvenOdd = lower.equals("evenodd");
                case "clip-rule" -> style.clipEvenOdd = lower.equals("evenodd");
                case "stroke-linecap" -> style.lineCap = lower;
                case "stroke-linejoin" -> style.lineJoin = lower;
                case "stroke-miterlimit" -> style.miterLimit = Math.max(1, number(value, style.miterLimit));
                case "visibility" -> style.visible = lower.equals("visible");
                default -> {
                    // Other properties are read where they apply.
                }
            }
        }
        return style;
    }

    private static double fraction(String value, double fallback)
    {
        String text = value.trim();
        double result = text.endsWith("%") ? number(text.substring(0, text.length() - 1), fallback * 100) / 100 : number(text, fallback);
        return Math.max(0, Math.min(1, result));
    }

    private static double number(String value, double fallback)
    {
        try
        {
            double result = Double.parseDouble(value.trim());
            return Double.isFinite(result) ? result : fallback;
        }
        catch (RuntimeException e)
        {
            return fallback;
        }
    }

    private static double[] numbers(String value)
    {
        if (value == null || value.isBlank())
            return new double[0];
        List<Double> result = new ArrayList<>();
        PathTokenizer tokens = new PathTokenizer(value);
        try
        {
            while (tokens.hasMore())
                result.add(tokens.number());
        }
        catch (IllegalArgumentException e)
        {
            // Use the numbers read before the error.
        }
        return result.stream().mapToDouble(Double::doubleValue).toArray();
    }

    /** Converts a length to user units; percentages are relative to {@code reference}. */
    private static double length(String value, double reference, double fallback)
    {
        if (value == null)
            return fallback;
        Matcher matcher = NUMBER.matcher(value);
        if (!matcher.matches())
            return fallback;
        double number = Double.parseDouble(matcher.group(1));
        double result = switch (matcher.group(2).toLowerCase(Locale.ROOT))
        {
            case "", "px" -> number;
            case "%" -> number * reference / 100;
            case "pt" -> number * 4 / 3;
            case "pc" -> number * 16;
            case "mm" -> number * 96 / 25.4;
            case "cm" -> number * 96 / 2.54;
            case "in" -> number * 96;
            case "em", "rem" -> number * 16;
            case "ex" -> number * 8;
            default -> Double.NaN;
        };
        return Double.isFinite(result) ? result : fallback;
    }

    private static Double absoluteLength(String value)
    {
        if (value == null || value.trim().endsWith("%"))
            return null;
        double result = length(value, 0, Double.NaN);
        return Double.isNaN(result) ? null : result;
    }

    private record Matrix(double a, double b, double c, double d, double e, double f)
    {
        static final Matrix IDENTITY = new Matrix(1, 0, 0, 1, 0, 0);

        static Matrix translate(double x, double y)
        {
            return new Matrix(1, 0, 0, 1, x, y);
        }

        Matrix times(Matrix o)
        {
            return new Matrix(a * o.a + c * o.b, b * o.a + d * o.b, a * o.c + c * o.d, b * o.c + d * o.d,
                a * o.e + c * o.f + e, b * o.e + d * o.f + f);
        }

        double x(double px, double py)
        {
            return a * px + c * py + e;
        }

        double y(double px, double py)
        {
            return b * px + d * py + f;
        }

        double det()
        {
            return a * d - b * c;
        }

        Matrix inverse()
        {
            double det = det();
            if (Math.abs(det) < 1e-12 || !Double.isFinite(det))
                return null;
            return new Matrix(d / det, -b / det, -c / det, a / det, (c * f - d * e) / det, (b * e - a * f) / det);
        }
    }

    private static Matrix transform(String value)
    {
        Matrix result = Matrix.IDENTITY;
        if (value == null)
            return result;
        Matcher matcher = TRANSFORM.matcher(value);
        while (matcher.find())
        {
            double[] v = numbers(matcher.group(2));
            Matrix next = switch (matcher.group(1))
            {
                case "matrix" -> v.length == 6 ? new Matrix(v[0], v[1], v[2], v[3], v[4], v[5]) : null;
                case "translate" -> v.length >= 1 ? Matrix.translate(v[0], v.length > 1 ? v[1] : 0) : null;
                case "scale" -> v.length >= 1 ? new Matrix(v[0], 0, 0, v.length > 1 ? v[1] : v[0], 0, 0) : null;
                case "rotate" -> {
                    if (v.length < 1)
                        yield null;
                    double radians = Math.toRadians(v[0]);
                    Matrix rotation = new Matrix(Math.cos(radians), Math.sin(radians), -Math.sin(radians), Math.cos(radians), 0, 0);
                    yield v.length >= 3 ? Matrix.translate(v[1], v[2]).times(rotation).times(Matrix.translate(-v[1], -v[2])) : rotation;
                }
                case "skewX" -> v.length >= 1 ? new Matrix(1, 0, Math.tan(Math.toRadians(v[0])), 1, 0, 0) : null;
                case "skewY" -> v.length >= 1 ? new Matrix(1, Math.tan(Math.toRadians(v[0])), 0, 1, 0, 0) : null;
                default -> null;
            };
            if (next != null)
                result = result.times(next);
        }
        return result;
    }

    private static Matrix viewBoxTransform(double[] viewBox, double viewportWidth, double viewportHeight, String aspect)
    {
        double sx = viewportWidth / viewBox[2];
        double sy = viewportHeight / viewBox[3];
        String[] tokens = aspect == null ? new String[0] : aspect.trim().split("\\s+");
        int index = tokens.length > 0 && tokens[0].equals("defer") ? 1 : 0;
        String align = tokens.length > index ? tokens[index] : "xMidYMid";
        if (align.equals("none"))
            return new Matrix(sx, 0, 0, sy, -viewBox[0] * sx, -viewBox[1] * sy);
        boolean slice = tokens.length > index + 1 && tokens[index + 1].equals("slice");
        double scale = slice ? Math.max(sx, sy) : Math.min(sx, sy);
        double ax = align.startsWith("xMin") ? 0 : align.startsWith("xMax") ? 1 : 0.5;
        double ay = align.endsWith("YMin") ? 0 : align.endsWith("YMax") ? 1 : 0.5;
        return new Matrix(scale, 0, 0, scale, -viewBox[0] * scale + (viewportWidth - viewBox[2] * scale) * ax,
            -viewBox[1] * scale + (viewportHeight - viewBox[3] * scale) * ay);
    }

    private static final Map<String, Integer> NAMED_COLORS = new HashMap<>();
    static
    {
        String[] names = ("black 000000 white ffffff red ff0000 green 008000 blue 0000ff yellow ffff00 cyan 00ffff "
            + "aqua 00ffff magenta ff00ff fuchsia ff00ff gray 808080 grey 808080 silver c0c0c0 maroon 800000 "
            + "olive 808000 lime 00ff00 teal 008080 navy 000080 purple 800080 orange ffa500 pink ffc0cb "
            + "brown a52a2a gold ffd700 darkgray a9a9a9 darkgrey a9a9a9 lightgray d3d3d3 lightgrey d3d3d3 "
            + "darkred 8b0000 darkgreen 006400 darkblue 00008b darkorange ff8c00 orangered ff4500 crimson dc143c "
            + "tomato ff6347 coral ff7f50 salmon fa8072 indigo 4b0082 violet ee82ee turquoise 40e0d0 "
            + "skyblue 87ceeb steelblue 4682b4 royalblue 4169e1 dodgerblue 1e90ff deepskyblue 00bfff "
            + "slategray 708090 slategrey 708090 dimgray 696969 dimgrey 696969 whitesmoke f5f5f5 gainsboro dcdcdc "
            + "lightblue add8e6 lightgreen 90ee90 limegreen 32cd32 forestgreen 228b22 seagreen 2e8b57 "
            + "darkslategray 2f4f4f darkslategrey 2f4f4f midnightblue 191970 hotpink ff69b4 deeppink ff1493 "
            + "firebrick b22222 chocolate d2691e tan d2b48c beige f5f5dc ivory fffff0 khaki f0e68c "
            + "goldenrod daa520 plum dda0dd orchid da70d6 lavender e6e6fa mediumpurple 9370db "
            + "cornflowerblue 6495ed cadetblue 5f9ea0 aquamarine 7fffd4 mintcream f5fffa snow fffafa").split(" ");
        for (int i = 0; i + 1 < names.length; i += 2)
            NAMED_COLORS.put(names[i], 0xff000000 | Integer.parseInt(names[i + 1], 16));
    }

    /** Parses a CSS color to non-premultiplied ARGB, or null if it is not a color. */
    static Integer color(String value)
    {
        String text = value.trim().toLowerCase(Locale.ROOT);
        if (text.equals("transparent"))
            return 0;
        if (text.startsWith("#"))
        {
            String hex = text.substring(1);
            if (!hex.matches("[0-9a-f]+"))
                return null;
            if (hex.length() == 3 || hex.length() == 4)
            {
                StringBuilder expanded = new StringBuilder();
                for (char c : hex.toCharArray())
                    expanded.append(c).append(c);
                hex = expanded.toString();
            }
            if (hex.length() == 6)
                return 0xff000000 | Integer.parseInt(hex, 16);
            if (hex.length() == 8)
            {
                long rgba = Long.parseLong(hex, 16);
                return (int) ((rgba & 0xff) << 24 | rgba >>> 8);
            }
            return null;
        }
        int open = text.indexOf('(');
        if (open > 0 && text.endsWith(")"))
        {
            String function = text.substring(0, open).trim();
            String[] parts = text.substring(open + 1, text.length() - 1).trim().split("[\\s,/]+");
            if (parts.length < 3)
                return null;
            double a = parts.length > 3 ? fraction(parts[3], 1) : 1;
            double r;
            double g;
            double b;
            if (function.equals("rgb") || function.equals("rgba"))
            {
                r = channel(parts[0]);
                g = channel(parts[1]);
                b = channel(parts[2]);
            }
            else if (function.equals("hsl") || function.equals("hsla"))
            {
                double h = ((number(parts[0].replace("deg", ""), 0) % 360) + 360) % 360 / 360;
                double s = fraction(parts[1], 0);
                double l = fraction(parts[2], 0);
                double q = l < 0.5 ? l * (1 + s) : l + s - l * s;
                double p = 2 * l - q;
                r = hue(p, q, h + 1.0 / 3);
                g = hue(p, q, h);
                b = hue(p, q, h - 1.0 / 3);
            }
            else
                return null;
            return (int) Math.round(a * 255) << 24 | (int) Math.round(r * 255) << 16
                | (int) Math.round(g * 255) << 8 | (int) Math.round(b * 255);
        }
        return NAMED_COLORS.get(text);
    }

    private static double channel(String value)
    {
        double result = value.endsWith("%") ? number(value.substring(0, value.length() - 1), 0) / 100 : number(value, 0) / 255;
        return Math.max(0, Math.min(1, result));
    }

    private static double hue(double p, double q, double t)
    {
        t = t < 0 ? t + 1 : t > 1 ? t - 1 : t;
        if (t < 1.0 / 6)
            return p + (q - p) * 6 * t;
        if (t < 0.5)
            return q;
        if (t < 2.0 / 3)
            return p + (q - p) * (2.0 / 3 - t) * 6;
        return p;
    }

    /** Device-space polylines plus their user-space bounding box {minX, minY, maxX, maxY}. */
    private record Shape(List<double[]> paths, List<Boolean> closed, double[] bounds) {}

    private static final class PathTokenizer
    {
        private final String text;
        private int position;

        PathTokenizer(String text)
        {
            this.text = text;
        }

        private void skip()
        {
            while (position < text.length() && (Character.isWhitespace(text.charAt(position)) || text.charAt(position) == ','))
                position++;
        }

        boolean hasMore()
        {
            skip();
            return position < text.length();
        }

        boolean atCommand()
        {
            skip();
            return position < text.length() && "MmLlHhVvCcSsQqTtAaZz".indexOf(text.charAt(position)) >= 0;
        }

        char command()
        {
            skip();
            return text.charAt(position++);
        }

        boolean flag()
        {
            skip();
            char c = position < text.length() ? text.charAt(position) : ' ';
            if (c != '0' && c != '1')
                throw new IllegalArgumentException("Invalid arc flag");
            position++;
            return c == '1';
        }

        double number()
        {
            skip();
            int start = position;
            if (position < text.length() && (text.charAt(position) == '+' || text.charAt(position) == '-'))
                position++;
            boolean digits = false;
            while (position < text.length() && Character.isDigit(text.charAt(position)))
            {
                position++;
                digits = true;
            }
            if (position < text.length() && text.charAt(position) == '.')
            {
                position++;
                while (position < text.length() && Character.isDigit(text.charAt(position)))
                {
                    position++;
                    digits = true;
                }
            }
            if (!digits)
                throw new IllegalArgumentException("Expected a number");
            if (position < text.length() && (text.charAt(position) == 'e' || text.charAt(position) == 'E'))
            {
                int exponent = position++;
                if (position < text.length() && (text.charAt(position) == '+' || text.charAt(position) == '-'))
                    position++;
                int exponentDigits = position;
                while (position < text.length() && Character.isDigit(text.charAt(position)))
                    position++;
                if (position == exponentDigits)
                    position = exponent;
            }
            double value = Double.parseDouble(text.substring(start, position));
            if (!Double.isFinite(value))
                throw new IllegalArgumentException("Invalid number");
            return value;
        }
    }

    /** Flattens user-space geometry into device-space polylines. */
    private final class PathBuilder
    {
        final Matrix matrix;
        final double scale;
        final List<double[]> paths = new ArrayList<>();
        final List<Boolean> closed = new ArrayList<>();
        final double[] bounds = { Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY };
        double[] current = new double[32];
        int count;
        double startX;
        double startY;
        double lastX;
        double lastY;

        PathBuilder(Matrix matrix)
        {
            this.matrix = matrix;
            this.scale = Math.sqrt(Math.abs(matrix.det()));
        }

        private void add(double x, double y) throws IOException
        {
            if (++points > MAX_POINTS)
                throw new IOException("SVG is too complex");
            bounds[0] = Math.min(bounds[0], x);
            bounds[1] = Math.min(bounds[1], y);
            bounds[2] = Math.max(bounds[2], x);
            bounds[3] = Math.max(bounds[3], y);
            if (count * 2 + 2 > current.length)
                current = Arrays.copyOf(current, current.length * 2);
            current[count * 2] = matrix.x(x, y);
            current[count * 2 + 1] = matrix.y(x, y);
            count++;
            lastX = x;
            lastY = y;
        }

        private void flush(boolean close)
        {
            if (count > 0)
            {
                paths.add(Arrays.copyOf(current, count * 2));
                closed.add(close);
            }
            count = 0;
        }

        void moveTo(double x, double y) throws IOException
        {
            flush(false);
            startX = x;
            startY = y;
            add(x, y);
        }

        private void begin() throws IOException
        {
            if (count == 0)
                add(startX, startY);
        }

        void lineTo(double x, double y) throws IOException
        {
            begin();
            add(x, y);
        }

        private int segments(double... user)
        {
            double length = 0;
            for (int i = 2; i < user.length; i += 2)
                length += Math.hypot(user[i] - user[i - 2], user[i + 1] - user[i - 1]);
            return (int) Math.max(1, Math.min(128, Math.ceil(Math.sqrt(length * scale * 2))));
        }

        void cubicTo(double x1, double y1, double x2, double y2, double x, double y) throws IOException
        {
            begin();
            double x0 = lastX;
            double y0 = lastY;
            int n = segments(x0, y0, x1, y1, x2, y2, x, y);
            for (int i = 1; i <= n; i++)
            {
                double t = (double) i / n;
                double u = 1 - t;
                add(u * u * u * x0 + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t * t * t * x,
                    u * u * u * y0 + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t * t * t * y);
            }
        }

        void quadTo(double x1, double y1, double x, double y) throws IOException
        {
            begin();
            double x0 = lastX;
            double y0 = lastY;
            int n = segments(x0, y0, x1, y1, x, y);
            for (int i = 1; i <= n; i++)
            {
                double t = (double) i / n;
                double u = 1 - t;
                add(u * u * x0 + 2 * u * t * x1 + t * t * x, u * u * y0 + 2 * u * t * y1 + t * t * y);
            }
        }

        /** Endpoint-parameterized elliptical arc (SVG implementation notes, appendix B.2.4). */
        void arcTo(double rx, double ry, double rotation, boolean large, boolean sweep, double x, double y) throws IOException
        {
            begin();
            double x1 = lastX;
            double y1 = lastY;
            if (x1 == x && y1 == y)
                return;
            rx = Math.abs(rx);
            ry = Math.abs(ry);
            if (rx == 0 || ry == 0)
            {
                add(x, y);
                return;
            }
            double phi = Math.toRadians(rotation);
            double cos = Math.cos(phi);
            double sin = Math.sin(phi);
            double dx = (x1 - x) / 2;
            double dy = (y1 - y) / 2;
            double x1p = cos * dx + sin * dy;
            double y1p = -sin * dx + cos * dy;
            double lambda = x1p * x1p / (rx * rx) + y1p * y1p / (ry * ry);
            if (lambda > 1)
            {
                rx *= Math.sqrt(lambda);
                ry *= Math.sqrt(lambda);
            }
            double numerator = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p;
            double denominator = rx * rx * y1p * y1p + ry * ry * x1p * x1p;
            double coefficient = denominator == 0 ? 0 : Math.sqrt(Math.max(0, numerator / denominator));
            if (large == sweep)
                coefficient = -coefficient;
            double cxp = coefficient * rx * y1p / ry;
            double cyp = -coefficient * ry * x1p / rx;
            double cx = cos * cxp - sin * cyp + (x1 + x) / 2;
            double cy = sin * cxp + cos * cyp + (y1 + y) / 2;
            double theta = angle(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry);
            double delta = angle((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry);
            if (!sweep && delta > 0)
                delta -= 2 * Math.PI;
            else if (sweep && delta < 0)
                delta += 2 * Math.PI;
            double radius = Math.max(rx, ry) * scale;
            double step = radius > 0.25 ? 2 * Math.acos(Math.max(-1, 1 - 0.1 / radius)) : Math.PI / 2;
            int n = (int) Math.max(1, Math.min(256, Math.ceil(Math.abs(delta) / step)));
            for (int i = 1; i < n; i++)
            {
                double t = theta + delta * i / n;
                add(cx + rx * Math.cos(t) * cos - ry * Math.sin(t) * sin, cy + rx * Math.cos(t) * sin + ry * Math.sin(t) * cos);
            }
            add(x, y);
        }

        void close()
        {
            if (count > 0)
            {
                lastX = startX;
                lastY = startY;
            }
            flush(true);
        }

        Shape finish()
        {
            flush(false);
            return paths.isEmpty() ? null : new Shape(paths, closed, bounds);
        }
    }

    private static double angle(double ux, double uy, double vx, double vy)
    {
        return Math.atan2(ux * vy - uy * vx, ux * vx + uy * vy);
    }

    private Shape shape(Element element, Matrix matrix) throws IOException
    {
        if (!Double.isFinite(matrix.det()) || Math.abs(matrix.det()) < 1e-12)
            return null;
        PathBuilder path = new PathBuilder(matrix);
        double diagonal = Math.sqrt((viewportWidth * viewportWidth + viewportHeight * viewportHeight) / 2);
        switch (element.getName())
        {
            case "path" -> path(element.getAttributeValue("d", ""), path);
            case "rect" -> {
                double x = length(element.getAttributeValue("x"), viewportWidth, 0);
                double y = length(element.getAttributeValue("y"), viewportHeight, 0);
                double w = length(element.getAttributeValue("width"), viewportWidth, 0);
                double h = length(element.getAttributeValue("height"), viewportHeight, 0);
                if (w <= 0 || h <= 0)
                    return null;
                double rx = length(element.getAttributeValue("rx"), viewportWidth, -1);
                double ry = length(element.getAttributeValue("ry"), viewportHeight, -1);
                if (rx < 0)
                    rx = Math.max(0, ry);
                if (ry < 0)
                    ry = rx;
                rx = Math.min(rx, w / 2);
                ry = Math.min(ry, h / 2);
                if (rx == 0 || ry == 0)
                {
                    path.moveTo(x, y);
                    path.lineTo(x + w, y);
                    path.lineTo(x + w, y + h);
                    path.lineTo(x, y + h);
                }
                else
                {
                    double k = 0.5522847498;
                    path.moveTo(x + rx, y);
                    path.lineTo(x + w - rx, y);
                    path.cubicTo(x + w - rx + k * rx, y, x + w, y + ry - k * ry, x + w, y + ry);
                    path.lineTo(x + w, y + h - ry);
                    path.cubicTo(x + w, y + h - ry + k * ry, x + w - rx + k * rx, y + h, x + w - rx, y + h);
                    path.lineTo(x + rx, y + h);
                    path.cubicTo(x + rx - k * rx, y + h, x, y + h - ry + k * ry, x, y + h - ry);
                    path.lineTo(x, y + ry);
                    path.cubicTo(x, y + ry - k * ry, x + rx - k * rx, y, x + rx, y);
                }
                path.close();
            }
            case "circle", "ellipse" -> {
                double cx = length(element.getAttributeValue("cx"), viewportWidth, 0);
                double cy = length(element.getAttributeValue("cy"), viewportHeight, 0);
                double rx;
                double ry;
                if (element.getName().equals("circle"))
                {
                    rx = length(element.getAttributeValue("r"), diagonal, 0);
                    ry = rx;
                }
                else
                {
                    rx = length(element.getAttributeValue("rx"), viewportWidth, -1);
                    ry = length(element.getAttributeValue("ry"), viewportHeight, -1);
                    if (rx < 0)
                        rx = ry;
                    if (ry < 0)
                        ry = rx;
                }
                if (rx <= 0 || ry <= 0)
                    return null;
                ellipse(path, cx, cy, rx, ry);
            }
            case "line" -> {
                path.moveTo(length(element.getAttributeValue("x1"), viewportWidth, 0),
                    length(element.getAttributeValue("y1"), viewportHeight, 0));
                path.lineTo(length(element.getAttributeValue("x2"), viewportWidth, 0),
                    length(element.getAttributeValue("y2"), viewportHeight, 0));
            }
            case "polyline", "polygon" -> {
                double[] values = numbers(element.getAttributeValue("points"));
                for (int i = 0; i + 1 < values.length; i += 2)
                {
                    if (i == 0)
                        path.moveTo(values[0], values[1]);
                    else
                        path.lineTo(values[i], values[i + 1]);
                }
                if (element.getName().equals("polygon"))
                    path.close();
            }
            default -> {
                return null;
            }
        }
        return path.finish();
    }

    private static void ellipse(PathBuilder path, double cx, double cy, double rx, double ry) throws IOException
    {
        double k = 0.5522847498;
        path.moveTo(cx + rx, cy);
        path.cubicTo(cx + rx, cy + k * ry, cx + k * rx, cy + ry, cx, cy + ry);
        path.cubicTo(cx - k * rx, cy + ry, cx - rx, cy + k * ry, cx - rx, cy);
        path.cubicTo(cx - rx, cy - k * ry, cx - k * rx, cy - ry, cx, cy - ry);
        path.cubicTo(cx + k * rx, cy - ry, cx + rx, cy - k * ry, cx + rx, cy);
        path.close();
    }

    /** Parses path data, rendering everything before the first error as the SVG specification requires. */
    private static void path(String data, PathBuilder path) throws IOException
    {
        PathTokenizer tokens = new PathTokenizer(data);
        char command = 0;
        char previous = 0;
        double x = 0;
        double y = 0;
        double controlX = 0;
        double controlY = 0;
        try
        {
            while (tokens.hasMore())
            {
                if (tokens.atCommand())
                    command = tokens.command();
                else if (command == 0 || Character.toUpperCase(command) == 'Z')
                    return;
                boolean relative = Character.isLowerCase(command);
                double ox = relative ? x : 0;
                double oy = relative ? y : 0;
                char upper = Character.toUpperCase(command);
                switch (upper)
                {
                    case 'M' -> {
                        x = ox + tokens.number();
                        y = oy + tokens.number();
                        path.moveTo(x, y);
                        command = relative ? 'l' : 'L';
                    }
                    case 'L' -> {
                        x = ox + tokens.number();
                        y = oy + tokens.number();
                        path.lineTo(x, y);
                    }
                    case 'H' -> {
                        x = ox + tokens.number();
                        path.lineTo(x, y);
                    }
                    case 'V' -> {
                        y = oy + tokens.number();
                        path.lineTo(x, y);
                    }
                    case 'C', 'S' -> {
                        double x1;
                        double y1;
                        if (upper == 'C')
                        {
                            x1 = ox + tokens.number();
                            y1 = oy + tokens.number();
                        }
                        else
                        {
                            x1 = previous == 'C' || previous == 'S' ? 2 * x - controlX : x;
                            y1 = previous == 'C' || previous == 'S' ? 2 * y - controlY : y;
                        }
                        controlX = ox + tokens.number();
                        controlY = oy + tokens.number();
                        x = ox + tokens.number();
                        y = oy + tokens.number();
                        path.cubicTo(x1, y1, controlX, controlY, x, y);
                    }
                    case 'Q', 'T' -> {
                        if (upper == 'Q')
                        {
                            controlX = ox + tokens.number();
                            controlY = oy + tokens.number();
                        }
                        else
                        {
                            controlX = previous == 'Q' || previous == 'T' ? 2 * x - controlX : x;
                            controlY = previous == 'Q' || previous == 'T' ? 2 * y - controlY : y;
                        }
                        x = ox + tokens.number();
                        y = oy + tokens.number();
                        path.quadTo(controlX, controlY, x, y);
                    }
                    case 'A' -> {
                        double rx = tokens.number();
                        double ry = tokens.number();
                        double rotation = tokens.number();
                        boolean large = tokens.flag();
                        boolean sweep = tokens.flag();
                        x = ox + tokens.number();
                        y = oy + tokens.number();
                        path.arcTo(rx, ry, rotation, large, sweep, x, y);
                    }
                    case 'Z' -> {
                        path.close();
                        x = path.startX;
                        y = path.startY;
                    }
                    default -> {
                        return;
                    }
                }
                previous = upper;
            }
        }
        catch (IllegalArgumentException | IndexOutOfBoundsException e)
        {
            // Malformed path data: keep what was parsed.
        }
    }

    /** Returns non-premultiplied ARGB for a device-space point. */
    private interface Paint
    {
        int argb(double x, double y);
    }

    private static Paint solid(int argb, double opacity)
    {
        int a = (int) Math.round((argb >>> 24) * Math.max(0, Math.min(1, opacity)));
        if (a == 0)
            return null;
        int color = a << 24 | argb & 0xffffff;
        return (x, y) -> color;
    }

    private Paint paint(String value, Style style, double opacity, Matrix matrix, double[] bounds)
    {
        String text = value.trim();
        if (text.isEmpty() || text.equalsIgnoreCase("none") || opacity <= 0)
            return null;
        if (text.regionMatches(true, 0, "url(", 0, 4))
        {
            int end = text.indexOf(')');
            if (end < 0)
                return null;
            Element target = reference(text.substring(0, end + 1));
            String fallback = text.substring(end + 1).trim();
            if (target != null && (target.getName().equals("linearGradient") || target.getName().equals("radialGradient")))
                return gradient(target, opacity, matrix, bounds);
            return fallback.isEmpty() ? null : paint(fallback, style, opacity, matrix, bounds);
        }
        Integer color = text.equalsIgnoreCase("currentcolor") ? color(style.color) : color(text);
        return solid(color == null ? 0xff000000 : color, opacity);
    }

    private Paint gradient(Element gradient, double opacity, Matrix matrix, double[] bounds)
    {
        List<Element> chain = new ArrayList<>();
        for (Element element = gradient; element != null && chain.size() < 8 && !chain.contains(element)
            && element.getName().endsWith("Gradient"); element = reference(href(element)))
            chain.add(element);
        List<Element> stops = List.of();
        for (Element element : chain)
        {
            List<Element> found = element.getChildren().stream()
                .filter(child -> child.getName().equals("stop") && isSvg(child)).toList();
            if (!found.isEmpty())
            {
                stops = found;
                break;
            }
        }
        if (stops.isEmpty())
            return null;
        double[] offsets = new double[stops.size()];
        int[] colors = new int[stops.size()];
        double previous = 0;
        for (int i = 0; i < stops.size(); i++)
        {
            Element stop = stops.get(i);
            Map<String, String> declarations = declarations(stop);
            offsets[i] = previous = Math.max(previous, fraction(stop.getAttributeValue("offset", "0"), 0));
            Integer color = color(declarations.getOrDefault("stop-color", "black"));
            int argb = color == null ? 0xff000000 : color;
            double a = (argb >>> 24) * fraction(declarations.getOrDefault("stop-opacity", "1"), 1) * opacity;
            colors[i] = (int) Math.round(Math.max(0, Math.min(255, a))) << 24 | argb & 0xffffff;
        }
        int last = colors[colors.length - 1];
        Paint lastColor = (last >>> 24) == 0 ? null : (x, y) -> last;
        if (stops.size() == 1)
            return lastColor;
        java.util.function.Function<String, String> attribute = name -> chain.stream()
            .map(element -> element.getAttributeValue(name)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        boolean boundingBox = !"userSpaceOnUse".equals(attribute.apply("gradientUnits"));
        Matrix gradientMatrix = matrix;
        if (boundingBox)
        {
            double w = bounds[2] - bounds[0];
            double h = bounds[3] - bounds[1];
            if (!(w > 0 && h > 0))
                return null;
            gradientMatrix = gradientMatrix.times(new Matrix(w, 0, 0, h, bounds[0], bounds[1]));
        }
        Matrix inverse = gradientMatrix.times(transform(attribute.apply("gradientTransform"))).inverse();
        if (inverse == null)
            return lastColor;
        String spread = attribute.apply("spreadMethod");
        double diagonal = Math.sqrt((viewportWidth * viewportWidth + viewportHeight * viewportHeight) / 2);
        if (gradient.getName().equals("linearGradient"))
        {
            double x1 = coordinate(attribute.apply("x1"), "0%", boundingBox, viewportWidth);
            double y1 = coordinate(attribute.apply("y1"), "0%", boundingBox, viewportHeight);
            double x2 = coordinate(attribute.apply("x2"), "100%", boundingBox, viewportWidth);
            double y2 = coordinate(attribute.apply("y2"), "0%", boundingBox, viewportHeight);
            double dx = x2 - x1;
            double dy = y2 - y1;
            double squared = dx * dx + dy * dy;
            if (squared == 0)
                return lastColor;
            return (x, y) -> {
                double px = inverse.x(x, y);
                double py = inverse.y(x, y);
                return sample(offsets, colors, spread(((px - x1) * dx + (py - y1) * dy) / squared, spread));
            };
        }
        double cx = coordinate(attribute.apply("cx"), "50%", boundingBox, viewportWidth);
        double cy = coordinate(attribute.apply("cy"), "50%", boundingBox, viewportHeight);
        double r = coordinate(attribute.apply("r"), "50%", boundingBox, diagonal);
        if (r <= 0)
            return lastColor;
        // Focal points (fx, fy) are ignored; the gradient is centered.
        return (x, y) -> sample(offsets, colors, spread(Math.hypot(inverse.x(x, y) - cx, inverse.y(x, y) - cy) / r, spread));
    }

    private static double coordinate(String value, String fallback, boolean boundingBox, double reference)
    {
        String text = value == null ? fallback : value.trim();
        if (boundingBox)
            return text.endsWith("%") ? number(text.substring(0, text.length() - 1), 0) / 100 : number(text, 0);
        return length(text, reference, 0);
    }

    private static double spread(double t, String method)
    {
        if ("repeat".equals(method))
            return t - Math.floor(t);
        if ("reflect".equals(method))
        {
            double period = t - 2 * Math.floor(t / 2);
            return period > 1 ? 2 - period : period;
        }
        return Math.max(0, Math.min(1, t));
    }

    private static int sample(double[] offsets, int[] colors, double t)
    {
        if (t <= offsets[0])
            return colors[0];
        for (int i = 1; i < offsets.length; i++)
        {
            if (t <= offsets[i])
            {
                double span = offsets[i] - offsets[i - 1];
                double f = span <= 0 ? 1 : (t - offsets[i - 1]) / span;
                int a = colors[i - 1];
                int b = colors[i];
                int result = 0;
                for (int shift = 0; shift <= 24; shift += 8)
                {
                    int ca = a >>> shift & 0xff;
                    int cb = b >>> shift & 0xff;
                    result |= (int) Math.round(ca + (cb - ca) * f) << shift;
                }
                return result;
            }
        }
        return colors[colors.length - 1];
    }

    private float[] clip(Map<String, String> declarations, Matrix matrix, double[] bounds, float[] parent) throws IOException
    {
        String value = declarations.get("clip-path");
        if (value == null || value.equalsIgnoreCase("none"))
            return parent;
        Element clipPath = reference(value);
        if (clipPath == null || !clipPath.getName().equals("clipPath"))
            return parent;
        Matrix clipMatrix = matrix.times(transform(clipPath.getAttributeValue("transform")));
        float[] mask = new float[width * height];
        if ("objectBoundingBox".equals(clipPath.getAttributeValue("clipPathUnits")))
        {
            // Bounding boxes are only computed for shapes, not groups.
            if (bounds == null)
                return parent;
            double w = bounds[2] - bounds[0];
            double h = bounds[3] - bounds[1];
            if (!(w > 0 && h > 0))
                return mask;
            clipMatrix = clipMatrix.times(new Matrix(w, 0, 0, h, bounds[0], bounds[1]));
        }
        Style style = apply(new Style(), declarations(clipPath));
        for (Element child : clipPath.getChildren())
            addClipShape(child, clipMatrix, style, mask, 0);
        if (parent != null)
            for (int i = 0; i < mask.length; i++)
                mask[i] *= parent[i];
        return mask;
    }

    private void addClipShape(Element element, Matrix matrix, Style parentStyle, float[] mask, int depth) throws IOException
    {
        if (!isSvg(element))
            return;
        Map<String, String> declarations = declarations(element);
        if ("none".equals(declarations.get("display")))
            return;
        Style style = apply(parentStyle, declarations);
        Matrix childMatrix = matrix.times(transform(element.getAttributeValue("transform")));
        if (element.getName().equals("use"))
        {
            Element target = reference(href(element));
            if (target != null && depth < MAX_USE_DEPTH)
                addClipShape(target, childMatrix.times(Matrix.translate(length(element.getAttributeValue("x"), viewportWidth, 0),
                    length(element.getAttributeValue("y"), viewportHeight, 0))), style, mask, depth + 1);
            return;
        }
        Shape shape = shape(element, childMatrix);
        if (shape == null || !style.visible)
            return;
        float[] coverage = rasterize(shape.paths(), style.clipEvenOdd);
        if (coverage != null)
            for (int i = 0; i < mask.length; i++)
                mask[i] = Math.max(mask[i], coverage[i]);
    }

    private void polygon(List<double[]> polygons, double... xy) throws IOException
    {
        points += xy.length / 2;
        if (points > MAX_POINTS)
            throw new IOException("SVG is too complex");
        double area = 0;
        int n = xy.length / 2;
        for (int i = 0; i < n; i++)
        {
            int j = (i + 1) % n;
            area += xy[2 * i] * xy[2 * j + 1] - xy[2 * j] * xy[2 * i + 1];
        }
        // Consistent winding lets overlapping stroke pieces union under the nonzero rule.
        if (area < 0)
        {
            for (int i = 0, j = n - 1; i < j; i++, j--)
            {
                double x = xy[2 * i];
                double y = xy[2 * i + 1];
                xy[2 * i] = xy[2 * j];
                xy[2 * i + 1] = xy[2 * j + 1];
                xy[2 * j] = x;
                xy[2 * j + 1] = y;
            }
        }
        polygons.add(xy);
    }

    private void circle(List<double[]> polygons, double cx, double cy, double r) throws IOException
    {
        int n = (int) Math.max(8, Math.min(96, Math.ceil(2 * Math.PI * r)));
        double[] xy = new double[n * 2];
        for (int i = 0; i < n; i++)
        {
            double t = 2 * Math.PI * i / n;
            xy[2 * i] = cx + r * Math.cos(t);
            xy[2 * i + 1] = cy + r * Math.sin(t);
        }
        polygon(polygons, xy);
    }

    /** Converts device-space polylines into stroke outline polygons. */
    private List<double[]> stroke(Shape shape, double width, Style style) throws IOException
    {
        double half = width / 2;
        List<double[]> polygons = new ArrayList<>();
        for (int p = 0; p < shape.paths().size(); p++)
        {
            double[] raw = shape.paths().get(p);
            boolean closed = shape.closed().get(p);
            double[] pts = new double[raw.length];
            int n = 0;
            for (int i = 0; i < raw.length; i += 2)
            {
                if (n > 0 && Math.abs(raw[i] - pts[2 * n - 2]) < 1e-9 && Math.abs(raw[i + 1] - pts[2 * n - 1]) < 1e-9)
                    continue;
                pts[2 * n] = raw[i];
                pts[2 * n + 1] = raw[i + 1];
                n++;
            }
            if (closed && n > 1 && Math.abs(pts[0] - pts[2 * n - 2]) < 1e-9 && Math.abs(pts[1] - pts[2 * n - 1]) < 1e-9)
                n--;
            if (n == 1)
            {
                if (style.lineCap.equals("round"))
                    circle(polygons, pts[0], pts[1], half);
                else if (style.lineCap.equals("square"))
                    polygon(polygons, pts[0] - half, pts[1] - half, pts[0] + half, pts[1] - half,
                        pts[0] + half, pts[1] + half, pts[0] - half, pts[1] + half);
                continue;
            }
            int segments = closed ? n : n - 1;
            for (int s = 0; s < segments; s++)
            {
                int a = s;
                int b = (s + 1) % n;
                double dx = pts[2 * b] - pts[2 * a];
                double dy = pts[2 * b + 1] - pts[2 * a + 1];
                double length = Math.hypot(dx, dy);
                double nx = -dy / length * half;
                double ny = dx / length * half;
                polygon(polygons, pts[2 * a] + nx, pts[2 * a + 1] + ny, pts[2 * b] + nx, pts[2 * b + 1] + ny,
                    pts[2 * b] - nx, pts[2 * b + 1] - ny, pts[2 * a] - nx, pts[2 * a + 1] - ny);
            }
            for (int i = closed ? 0 : 1; i < (closed ? n : n - 1); i++)
                join(polygons, pts, (i - 1 + n) % n, i, (i + 1) % n, half, style);
            if (!closed)
            {
                cap(polygons, pts[0], pts[1], pts[0] - pts[2], pts[1] - pts[3], half, style.lineCap);
                cap(polygons, pts[2 * n - 2], pts[2 * n - 1], pts[2 * n - 2] - pts[2 * n - 4],
                    pts[2 * n - 1] - pts[2 * n - 3], half, style.lineCap);
            }
        }
        return polygons;
    }

    private void join(List<double[]> polygons, double[] pts, int previous, int vertex, int next, double half, Style style) throws IOException
    {
        double x = pts[2 * vertex];
        double y = pts[2 * vertex + 1];
        if (style.lineJoin.equals("round"))
        {
            circle(polygons, x, y, half);
            return;
        }
        double dx1 = x - pts[2 * previous];
        double dy1 = y - pts[2 * previous + 1];
        double dx2 = pts[2 * next] - x;
        double dy2 = pts[2 * next + 1] - y;
        double length1 = Math.hypot(dx1, dy1);
        double length2 = Math.hypot(dx2, dy2);
        dx1 /= length1;
        dy1 /= length1;
        dx2 /= length2;
        dy2 /= length2;
        double cross = dx1 * dy2 - dy1 * dx2;
        if (Math.abs(cross) < 1e-9)
            return;
        double side = cross > 0 ? -1 : 1;
        double n1x = -dy1 * side;
        double n1y = dx1 * side;
        double n2x = -dy2 * side;
        double n2y = dx2 * side;
        double ax = x + n1x * half;
        double ay = y + n1y * half;
        double bx = x + n2x * half;
        double by = y + n2y * half;
        polygon(polygons, x, y, ax, ay, bx, by);
        if (style.lineJoin.startsWith("miter") || style.lineJoin.equals("arcs"))
        {
            double mx = n1x + n2x;
            double my = n1y + n2y;
            double length = Math.hypot(mx, my);
            if (length < 1e-9)
                return;
            mx /= length;
            my /= length;
            double cosHalf = mx * n1x + my * n1y;
            if (cosHalf > 1e-6 && 1 / cosHalf <= style.miterLimit)
                polygon(polygons, x, y, ax, ay, x + mx * half / cosHalf, y + my * half / cosHalf, bx, by);
        }
    }

    private void cap(List<double[]> polygons, double x, double y, double dx, double dy, double half, String cap) throws IOException
    {
        double length = Math.hypot(dx, dy);
        if (length == 0)
            return;
        dx /= length;
        dy /= length;
        if (cap.equals("round"))
            circle(polygons, x, y, half);
        else if (cap.equals("square"))
        {
            double nx = -dy * half;
            double ny = dx * half;
            polygon(polygons, x + nx, y + ny, x + nx + dx * half, y + ny + dy * half,
                x - nx + dx * half, y - ny + dy * half, x - nx, y - ny);
        }
    }

    /** Returns per-pixel coverage (0..1) using 4x4 supersampling, or null when nothing is covered. */
    private float[] rasterize(List<double[]> polygons, boolean evenOdd)
    {
        int sampleWidth = width * SUBSAMPLES;
        int sampleHeight = height * SUBSAMPLES;
        int edgeCount = 0;
        for (double[] polygon : polygons)
            if (polygon.length >= 6)
                edgeCount += polygon.length / 2;
        if (edgeCount == 0)
            return null;
        double[] topX = new double[edgeCount];
        double[] topY = new double[edgeCount];
        double[] bottomY = new double[edgeCount];
        double[] slope = new double[edgeCount];
        int[] direction = new int[edgeCount];
        int edges = 0;
        double minimumY = Double.POSITIVE_INFINITY;
        double maximumY = Double.NEGATIVE_INFINITY;
        for (double[] polygon : polygons)
        {
            int n = polygon.length / 2;
            if (n < 3)
                continue;
            for (int i = 0; i < n; i++)
            {
                int j = (i + 1) % n;
                double x0 = polygon[2 * i] * SUBSAMPLES;
                double y0 = polygon[2 * i + 1] * SUBSAMPLES;
                double x1 = polygon[2 * j] * SUBSAMPLES;
                double y1 = polygon[2 * j + 1] * SUBSAMPLES;
                if (y0 == y1 || !Double.isFinite(x0 + y0 + x1 + y1))
                    continue;
                int dir = 1;
                if (y0 > y1)
                {
                    double swap = x0;
                    x0 = x1;
                    x1 = swap;
                    swap = y0;
                    y0 = y1;
                    y1 = swap;
                    dir = -1;
                }
                topX[edges] = x0;
                topY[edges] = y0;
                bottomY[edges] = y1;
                slope[edges] = (x1 - x0) / (y1 - y0);
                direction[edges] = dir;
                minimumY = Math.min(minimumY, y0);
                maximumY = Math.max(maximumY, y1);
                edges++;
            }
        }
        if (edges == 0)
            return null;
        Integer[] order = new Integer[edges];
        for (int i = 0; i < edges; i++)
            order[i] = i;
        Arrays.sort(order, Comparator.comparingDouble(i -> topY[i]));
        int[] counts = new int[width * height];
        int[] active = new int[edges];
        int activeCount = 0;
        long[] crossings = new long[16];
        int next = 0;
        int firstRow = (int) Math.max(0, Math.floor(minimumY));
        int lastRow = (int) Math.min(sampleHeight, Math.ceil(maximumY));
        boolean covered = false;
        for (int row = firstRow; row < lastRow; row++)
        {
            double center = row + 0.5;
            while (next < edges && topY[order[next]] <= center)
                active[activeCount++] = order[next++];
            int crossingCount = 0;
            int kept = 0;
            for (int k = 0; k < activeCount; k++)
            {
                int edge = active[k];
                if (bottomY[edge] <= center)
                    continue;
                active[kept++] = edge;
                double x = topX[edge] + (center - topY[edge]) * slope[edge];
                x = Math.max(-2, Math.min(sampleWidth + 2, x));
                if (crossingCount == crossings.length)
                    crossings = Arrays.copyOf(crossings, crossings.length * 2);
                // Pack the x position (1/1024 sample precision) and winding direction into a sortable key.
                crossings[crossingCount++] = Math.round((x + 4) * 1024) << 1 | (direction[edge] > 0 ? 1 : 0);
            }
            activeCount = kept;
            if (crossingCount < 2)
                continue;
            Arrays.sort(crossings, 0, crossingCount);
            int winding = 0;
            int rowOffset = row / SUBSAMPLES * width;
            for (int k = 0; k < crossingCount - 1; k++)
            {
                winding += (crossings[k] & 1) == 1 ? 1 : -1;
                if (evenOdd ? (winding & 1) == 0 : winding == 0)
                    continue;
                double start = (crossings[k] >> 1) / 1024.0 - 4;
                double end = (crossings[k + 1] >> 1) / 1024.0 - 4;
                int from = Math.max(0, (int) Math.ceil(start - 0.5));
                int to = Math.min(sampleWidth, (int) Math.ceil(end - 0.5));
                for (int sample = from; sample < to; sample++)
                    counts[rowOffset + sample / SUBSAMPLES]++;
                covered |= from < to;
            }
        }
        if (!covered)
            return null;
        float[] coverage = new float[counts.length];
        for (int i = 0; i < counts.length; i++)
            coverage[i] = counts[i] / (float) (SUBSAMPLES * SUBSAMPLES);
        return coverage;
    }

    private void composite(float[] coverage, Paint paint, float[] clip)
    {
        if (coverage == null)
            return;
        for (int i = 0; i < coverage.length; i++)
        {
            float amount = coverage[i];
            if (clip != null)
                amount *= clip[i];
            if (amount <= 0)
                continue;
            int argb = paint.argb(i % width + 0.5, i / width + 0.5);
            float a = (argb >>> 24) / 255f * Math.min(1, amount);
            if (a <= 0)
                continue;
            float keep = 1 - a;
            red[i] = (argb >> 16 & 0xff) / 255f * a + red[i] * keep;
            green[i] = (argb >> 8 & 0xff) / 255f * a + green[i] * keep;
            blue[i] = (argb & 0xff) / 255f * a + blue[i] * keep;
            alpha[i] = a + alpha[i] * keep;
        }
    }
}
