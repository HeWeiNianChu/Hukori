package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.hypot

class PreparedInputPathTest {
    private fun baseline(points:List<InputPoint>,progress:Double,curve:InputCurve):InputPoint {
        val t=progress.coerceIn(0.0,1.0)
        val f=when(curve){InputCurve.LINEAR->t;InputCurve.EASE_IN->t*t;InputCurve.EASE_OUT->1-(1-t)*(1-t);InputCurve.EASE_IN_OUT->t*t*(3-2*t)}
        val lengths=points.zipWithNext { a,b -> hypot(b.x-a.x,b.y-a.y) };var remaining=f*lengths.sum()
        for(i in lengths.indices) {
            if(remaining<=lengths[i] || i==lengths.lastIndex) {
                val q=if(lengths[i]==0.0)0.0 else remaining/lengths[i]
                return InputPoint(points[i].x+(points[i+1].x-points[i].x)*q,points[i].y+(points[i+1].y-points[i].y)*q)
            }
            remaining-=lengths[i]
        }
        return points.last()
    }
    @Test fun preparedGeometryPreservesBaselineIncludingZeroSegmentsAndEveryCurve() {
        val shapes=listOf(listOf(InputPoint(1.0,2.0),InputPoint(40.0,81.0)),
            listOf(InputPoint(1.0,2.0),InputPoint(1.0,2.0)),
            listOf(InputPoint(0.0,0.0),InputPoint(0.0,0.0),InputPoint(3.0,4.0),InputPoint(3.0,4.0),InputPoint(23.0,4.0),InputPoint(23.0,4.0)),
            List(64) { InputPoint((it%7)*3.14,it*0.8) },List(5) { InputPoint(5.0,5.0) })
        for(points in shapes)for(curve in InputCurve.entries) {
            val path=PreparedInputPath(points)
            for(i in -5..105) {
                val expected=baseline(points,i/100.0,curve);val actual=path.at(i/100.0,curve)
                assertEquals(expected.x,actual.x,1e-9);assertEquals(expected.y,actual.y,1e-9)
            }
        }
    }
    @Test fun preparedPathOwnsItsGeometryAndHasExactEndpoints() {
        val points=mutableListOf(InputPoint(0.0,0.0),InputPoint(100.0,200.0));val path=PreparedInputPath(points)
        points[1]=InputPoint(20.0,20.0)
        assertEquals(InputPoint(50.0,100.0),path.at(0.5,InputCurve.LINEAR))
        assertEquals(InputPoint(0.0,0.0),path.at(0.0,InputCurve.LINEAR))
        assertEquals(InputPoint(100.0,200.0),path.at(1.0,InputCurve.LINEAR))
    }
}
