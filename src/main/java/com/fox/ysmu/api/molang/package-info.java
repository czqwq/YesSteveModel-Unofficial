/**
 * The Java 17 Molang declaration contract for external providers on Minecraft 1.7.10.
 *
 * <p>
 * Compile providers with the YSMU JAR on the compile classpath and annotation processor path. Annotate a public
 * class with {@link com.fox.ysmu.api.annotation.YsmEntityComponent} and each exported method with
 * {@link com.fox.ysmu.api.annotation.MolangFunction}. Static exports require no constructor. An instance export
 * declares {@code alwaysOrigin = true}, implements {@code EntityComponent<E>} on the owner, and needs a public
 * constructor taking exactly {@code AnimatableEntity<E>}. Inherited type parameters resolve against the owner.
 *
 * <p>
 * An optional leading {@link com.fox.ysmu.api.molang.MolangContextView} borrows its subject and sample for a
 * single call. Instance declarations use the component's exact subject. For defaults or a variadic tail, declare
 * {@code int argc} immediately after any context. It counts only the arguments supplied by the script. Defaults
 * form a continuous suffix of fixed arguments. A single function may use defaults or a typed variadic tail.
 *
 * <p>
 * Parameters are boolean, int, float or String. Overloads of a symbol must share the same owner, subject, scope,
 * effect and return contract. Both int and float use the F32 signature. Integer defaults retain their Java bits.
 * Scalar results also support boxed numbers and booleans. A nonfinite float or null boxed value means missing.
 * A null String becomes the empty string. Signed zero and false remain present.
 *
 * <p>
 * Composite results include public, non-generic flat records, FloatList, List&lt;String&gt;, List&lt;Entity&gt; and
 * lists of flat records. Record fields are primitive boolean, int, float or String. Providers supply immutable
 * lists with non-null elements and stable record accessors. Only primitive float, Entity and record results can
 * use {@link com.fox.ysmu.api.annotation.MolangNullable}.
 *
 * <p>
 * The namespace selects script names. The provider's source identifies its mod. The processor generates one
 * {@code MolangBindings} helper and a {@code META-INF/ysm/molang/} declaration per owner. Manual mode requires
 * one source-qualified precheck submission through {@link com.fox.ysmu.api.molang.MolangDeclarations} before
 * startup admission closes. Providers retain no ownership of host models, resources or network state.
 */
package com.fox.ysmu.api.molang;
