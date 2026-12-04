package com.assistant.common

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class UnitConverterTest {

    @Test
    fun `converts kilometers to miles`() {
        val r = UnitConverter.convert("10 km to miles") as UnitConverter.Result.Converted
        assertThat(r.value).isWithin(0.02).of(6.21)
        assertThat(r.unit).isEqualTo("mi")
        assertThat(r.spoken).contains("6.21 miles")
    }

    @Test
    fun `converts fahrenheit to celsius`() {
        val r = UnitConverter.convert("98.6 F to C") as UnitConverter.Result.Converted
        assertThat(r.value).isWithin(0.05).of(37.0)
        assertThat(r.unit).isEqualTo("°C")
    }

    @Test
    fun `converts kilograms to pounds`() {
        val r = UnitConverter.convert("5 kg in lbs") as UnitConverter.Result.Converted
        assertThat(r.value).isWithin(0.05).of(11.02)
        assertThat(r.unit).isEqualTo("lb")
    }

    @Test
    fun `computes percentages and tips`() {
        val r = UnitConverter.convert("15% of 240") as UnitConverter.Result.Converted
        assertThat(r.value).isWithin(0.001).of(36.0)
        assertThat(r.spoken).isEqualTo("15% of 240 is 36")

        val tip = UnitConverter.convert("20 percent tip on 85") as UnitConverter.Result.Converted
        assertThat(tip.value).isWithin(0.001).of(17.0)
    }

    @Test
    fun `rejects incompatible categories`() {
        assertThat(UnitConverter.convert("10 km to kg")).isEqualTo(UnitConverter.Result.Invalid)
        assertThat(UnitConverter.convert("hello world")).isEqualTo(UnitConverter.Result.Invalid)
    }
}
