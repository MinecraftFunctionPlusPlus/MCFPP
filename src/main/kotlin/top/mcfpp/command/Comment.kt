package top.mcfpp.command

class Comment(comment: String, commentLevel: CommentLevel = CommentLevel.INFO) : Command(comment) {

    val level: CommentLevel = commentLevel

}

enum class CommentLevel{
    DEBUG, INFO, WARN, ERROR
}
