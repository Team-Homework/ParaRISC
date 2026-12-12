package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 单个架构寄存器的重命名表项与分支检查点快照。 */
class RATEntry(
  index: Int = 1,
  robEntries: Int = 32,
  checkpoints: Int = 4
) extends LocalLogic {
  require(index >= 1 && index < 32)
  require(robEntries > 1)
  require(checkpoints > 1)

  private val robIdBits = log2Ceil(robEntries)
  private val cpBits = log2Ceil(checkpoints)

  val io = IO(new Bundle {
    val dispatch = new Bundle {
      val valid = Input(Bool())
      val writes = Input(Bool())
      val rd = Input(UInt(5.W))
      val rob_id = Input(UInt(robIdBits.W))
    }
    val retire = new Bundle {
      val valid = Input(Bool())
      val writes = Input(Bool())
      val rd = Input(UInt(5.W))
      val rob_id = Input(UInt(robIdBits.W))
    }
    val checkpoint = new Bundle {
      val heads = Input(Vec(checkpoints, UInt(robIdBits.W)))
      val valid = Input(UInt(checkpoints.W))
      val free = Input(UInt(cpBits.W))
      val restore = Input(UInt(checkpoints.W))
      val squash = Input(Bool())
    }
    val mapped = Output(Bool())
    val rob_id = Output(UInt(robIdBits.W))
  })

  // 主表，当前存储和4份快照
  val mapped = RegInit(false.B)
  val rob_id = Reg(UInt(robIdBits.W))
  val saved_mapped = Reg(Vec(checkpoints, Bool()))
  val saved_rob_id = Reg(Vec(checkpoints, UInt(robIdBits.W)))

  // 本拍分派或提交是否命中当前寄存器
  val newWriter = io.dispatch.writes && io.dispatch.rd === index.U
  val committing = io.retire.valid && io.retire.writes && io.retire.rd === index.U

  // 主表更新优先级：retire < dispatch < squash
  // 有效对当前index提交且当前index有依赖，而且依赖就是提交的rob_id，还未被覆盖
  when(committing && mapped && rob_id === io.retire.rob_id) {
    mapped := false.B
  }

  // 有新分派的依赖
  when(io.dispatch.valid && newWriter) {
    mapped := true.B
    rob_id := io.dispatch.rob_id
  }

  when(io.checkpoint.squash) {
    val restored = Mux1H(io.checkpoint.restore.asBools, saved_rob_id.toSeq)
    // 恢复同拍若恰好提交该指令，则直接解除依赖
    mapped := Mux1H(io.checkpoint.restore.asBools, saved_mapped.toSeq) &&
      !(committing && restored === io.retire.rob_id)
    rob_id := restored
  }

  // 快照更新：所有槽跟随提交清理，指定空闲槽每拍预写最新归属
  for(c <- 0 until checkpoints) {
    // 清理快照中已经提交的rob_id依赖
    when(committing && saved_rob_id(c) === io.checkpoint.heads(c)) {
      saved_mapped(c) := false.B
    }

    // 向free的槽预写本周期上升沿状态
    when(!io.checkpoint.valid(c) && io.checkpoint.free === c.U) {
      // 下一状态rob_id
      val next_id = Mux(newWriter, io.dispatch.rob_id, rob_id)
      saved_rob_id(c) := next_id
      // 下一状态mapped
      saved_mapped(c) := (newWriter || mapped) && !(committing && next_id === io.checkpoint.heads(c))
    }
  }

  io.mapped := mapped
  io.rob_id := rob_id
}
