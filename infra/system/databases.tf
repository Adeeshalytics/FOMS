locals { databases = toset(["foms", "settlement"]) }

ephemeral "random_password" "database" {
  for_each = local.databases
  length   = 32
  special  = false
}

resource "aws_ssm_parameter" "password" {
  for_each         = local.databases
  name             = "/foms/${each.key}-database-password"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.database[each.key].result
  value_wo_version = 1 # the value is written only when this number changes
}

# Read back what was stored. A new random value exists in every run, so using it here directly could give the database
# another password than the parameter if an apply stops halfway.
ephemeral "aws_ssm_parameter" "password" {
  for_each = local.databases
  arn      = aws_ssm_parameter.password[each.key].arn
}

resource "aws_db_subnet_group" "main" {
  name       = "foms"
  subnet_ids = aws_subnet.database[*].id
}

resource "aws_db_instance" "this" {
  for_each               = local.databases
  identifier             = "${each.key}-database"
  engine                 = "postgres"
  engine_version         = "16"
  instance_class         = "db.t4g.micro"
  allocated_storage      = 20
  storage_type           = "gp3"
  storage_encrypted      = true
  db_name                = each.key
  username               = each.key
  password_wo            = ephemeral.aws_ssm_parameter.password[each.key].value
  password_wo_version    = 1
  db_subnet_group_name   = aws_db_subnet_group.main.name
  vpc_security_group_ids = [aws_security_group.this["${each.key}-database"].id]
  publicly_accessible    = false

  # Demo data: destroy removes everything and leaves nothing that costs money.
  backup_retention_period  = 0
  delete_automated_backups = true
  skip_final_snapshot      = true
}
