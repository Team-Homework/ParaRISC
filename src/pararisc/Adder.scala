package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

// 合并(gl, pl)与(gh, ph)
class CarryPrefix extends LocalLogic {
  val io = IO(new Bundle {
    val gh = Input(Bool())
    val ph = Input(Bool())
    val gl = Input(Bool())
    val pl = Input(Bool())

    val g = Output(Bool())
    val p = Output(Bool())
  })

  io.g := io.gh || (io.ph && io.gl)
  io.p := io.ph && io.pl
}

// 加法器
object Adder32 {
  // 构造函数
  def apply(a: UInt, b: UInt, cin: Bool = false.B): UInt = {
    val adder = Module(new Adder32)
    adder.io.a := a
    adder.io.b := b
    adder.io.cin := cin
    adder.io.sum
  }
}

class Adder32 extends LocalLogic {
  val io = IO(new Bundle {
    val a = Input(UInt(32.W))
    val b = Input(UInt(32.W))
    val cin = Input(Bool())

    val sum = Output(UInt(32.W))
  })

  // p 表示传递进位，g 表示产生进位
  val propagate = io.a ^ io.b
  val generate = io.a & io.b

  // 4位一组，每组能否传递进位，只有每一位都能传递这一组才能传递进位
  val groupP = (0 until 8).map { k =>
    propagate(4 * k + 3, 4 * k).andR
  }

  // 4位一组，每组能否自行产生进位，只有某位能产生进位然后其高位均能传递进位此组才能产生进位
  val groupG = (0 until 8).map { k =>
    val p = propagate(4 * k + 3, 4 * k)
    val g = generate(4 * k + 3, 4 * k)

    g(3) ||
      (p(3) && g(2)) ||
      (p(3) && p(2) && g(1)) ||
      (p(3) && p(2) && p(1) && g(0))
  }

  // 对每组G,P做"前缀和"，步长倍增
  var prefix = groupG.zip(groupP) // prefix = [(G0, P0), (G1, P1), (G2, P2), ..., (G7, P7)]
  for (level <- 0 until 3) {
    val distance = 1 << level // 合并两个长度distance * 4的组
    val previous = prefix

    prefix = (0 until 8).map { k =>
      if (k < distance) {
        previous(k)
      } else {
        val cell = Module(new CarryPrefix)
        cell.io.gh := previous(k)._1
        cell.io.ph := previous(k)._2
        cell.io.gl := previous(k - distance)._1
        cell.io.pl := previous(k - distance)._2

        (cell.io.g, cell.io.p)
      }
    }
  }

  // 加入低位输入计算每一组是否有进位，得到k + 1组的低位输入，最低位可能有输入是由于有负数
  val carry = Seq(io.cin) ++ (0 until 7).map { k =>
    prefix(k)._1 || (prefix(k)._2 && io.cin)
  }

  // 各组求和后，从高位到低位拼接
  io.sum := Cat((0 until 8).reverse.map { k =>
    (io.a(4 * k + 3, 4 * k) + io.b(4 * k + 3, 4 * k) + carry(k).asUInt)(3, 0)
  })
}
